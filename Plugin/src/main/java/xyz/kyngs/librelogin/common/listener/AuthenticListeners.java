/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package xyz.kyngs.librelogin.common.listener;

import org.jetbrains.annotations.Nullable;
import xyz.kyngs.librelogin.api.BiHolder;
import xyz.kyngs.librelogin.api.PlatformHandle;
import xyz.kyngs.librelogin.api.database.User;
import xyz.kyngs.librelogin.api.event.events.AuthenticatedEvent;
import xyz.kyngs.librelogin.api.premium.PremiumException;
import xyz.kyngs.librelogin.api.premium.PremiumUser;
import xyz.kyngs.librelogin.common.AuthenticLibreLogin;
import xyz.kyngs.librelogin.common.authorization.ProfileConflictResolutionStrategy;
import xyz.kyngs.librelogin.common.command.InvalidCommandArgument;
import xyz.kyngs.librelogin.common.config.ConfigurationKeys;
import xyz.kyngs.librelogin.common.database.AuthenticUser;
import xyz.kyngs.librelogin.common.event.events.AuthenticAuthenticatedEvent;

import java.net.InetAddress;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.regex.Pattern;

public class AuthenticListeners<Plugin extends AuthenticLibreLogin<P, S>, P, S> {

    @SuppressWarnings("RegExpSimplifiable") //I don't believe you
    private static final Pattern NAME_PATTERN = Pattern.compile("[a-zA-Z0-9_]*");

    protected final Plugin plugin;
    protected final PlatformHandle<P, S> platformHandle;

    public AuthenticListeners(Plugin plugin) {
        this.plugin = plugin;
        platformHandle = plugin.getPlatformHandle();
    }

    protected void onPostLogin(P player, User user) {
        var ip = platformHandle.getIP(player);
        var uuid = platformHandle.getUUIDForPlayer(player);
        if (plugin.fromFloodgate(uuid)) return;

        if (user == null) {
            user = plugin.getDatabaseProvider().getByUUID(uuid);
        }
        var sessionTime = Duration.ofSeconds(plugin.getConfiguration().get(ConfigurationKeys.SESSION_TIMEOUT));

        if (user.autoLoginEnabled()) {
            plugin.delay(() -> plugin.getPlatformHandle().getAudienceForPlayer(player).sendMessage(plugin.getMessages().getMessage("info-premium-logged-in")), 500);
            plugin.getEventProvider().fire(plugin.getEventTypes().authenticated, new AuthenticAuthenticatedEvent<>(user, player, plugin, AuthenticatedEvent.AuthenticationReason.PREMIUM));
        } else if (sessionHolds(user, ip, sessionTime)) {
            plugin.delay(() -> plugin.getPlatformHandle().getAudienceForPlayer(player).sendMessage(plugin.getMessages().getMessage("info-session-logged-in")), 500);
            plugin.getEventProvider().fire(plugin.getEventTypes().authenticated, new AuthenticAuthenticatedEvent<>(user, player, plugin, AuthenticatedEvent.AuthenticationReason.SESSION));
        } else {
            plugin.getAuthorizationProvider().startTracking(user, player);
        }

        user.setLastSeen(Timestamp.valueOf(LocalDateTime.now()));

        var finalUser = user;
        plugin.delay(() -> plugin.getDatabaseProvider().updateUser(finalUser), 0);

    }

    protected void onPlayerDisconnect(P player) {
        plugin.onExit(player);
        plugin.getAuthorizationProvider().onExit(player);
    }

    protected PreLoginResult onPreLogin(String username, InetAddress address) {
        if (username.length() > 16 || !NAME_PATTERN.matcher(username).matches()) {
            return new PreLoginResult(PreLoginState.DENIED, plugin.getMessages().getMessage("kick-illegal-username"), null);
        }

        PremiumUser mojangData;

        try {
            mojangData = plugin.getPremiumProvider().getUserForName(username);
        } catch (PremiumException e) {
            // Pillage: Mojang is unreachable. A name we already know with exactly these capitals is decided
            // from our own row: premium rows stay online (the Velocity profile check refuses a different
            // Mojang account), offline rows go to /login or /register. Unknown names are denied as before.
            var known = plugin.getDatabaseProvider().getByName(username);
            if (known != null && known.getLastNickname().contentEquals(username)) {
                if (known.getPremiumUUID() != null) {
                    plugin.getLogger().warn("Mojang API unavailable (%s), letting %s in as premium from the stored row".formatted(e.getIssue(), username));
                    return new PreLoginResult(PreLoginState.FORCE_ONLINE, null, known);
                }
                plugin.getLogger().warn("Mojang API unavailable (%s), letting %s in as offline from the stored row".formatted(e.getIssue(), username));
                return offline(username);
            }

            var message = switch (e.getIssue()) {
                case THROTTLED -> plugin.getMessages().getMessage("kick-premium-error-throttled");
                default -> {
                    plugin.getLogger().error("Encountered an exception while communicating with the Mojang API!");
                    e.printStackTrace();
                    yield plugin.getMessages().getMessage("kick-premium-error-undefined");
                }
            };

            return new PreLoginResult(PreLoginState.DENIED, message, null);
        }

        if (mojangData == null) {
            // A user with this name does not exist in the Mojang database. It is impossible for this user to be premium.
            User user;
            try {
                user = checkAndValidateByName(username, null, true, address);
            } catch (InvalidCommandArgument e) {
                return new PreLoginResult(PreLoginState.DENIED, e.getUserFuckUp(), null);
            }

            //noinspection ConstantConditions //kyngs: There's no way IntelliJ is right
            if (user.getPremiumUUID() != null) {
                // We will have to encrypt, otherwise someone could forcefully disable other user's premium autologin
                return new PreLoginResult(PreLoginState.FORCE_ONLINE, null, user);
            }
        } else {

            // A user with this name exists in the Mojang database, we need to figure out whether to encrypt
            var premiumID = mojangData.uuid();
            var user = plugin.getDatabaseProvider().getByPremiumUUID(premiumID);

            if (user == null) {
                User userByName;
                try {
                    userByName = checkAndValidateByName(username, mojangData, true, address);
                } catch (InvalidCommandArgument e) {
                    return new PreLoginResult(PreLoginState.DENIED, e.getUserFuckUp(), null);
                }

                // The following condition may be true if we've generated a new user
                //noinspection ConstantConditions //kyngs: There's no way IntelliJ is right
                if (userByName.autoLoginEnabled())
                    return new PreLoginResult(PreLoginState.FORCE_ONLINE, null, userByName);
            } else {
                User byName;
                try {
                    byName = checkAndValidateByName(username, mojangData, false, address);
                } catch (InvalidCommandArgument e) {
                    return new PreLoginResult(PreLoginState.DENIED, e.getUserFuckUp(), null);
                }

                if (byName != null && !user.equals(byName)) {
                    // A user with this name already exists, however, it is not the same user as the premium one.
                    return handleProfileConflict(user, byName);
                }

                if (!mojangData.reliable()) {
                    plugin.getLogger().warn("User %s has probably changed their name. Data returned from Mojang API is not reliable, faking a new one using the current nickname.".formatted(username));
                    mojangData = new PremiumUser(mojangData.uuid(), username, false);
                }

                if (!user.getLastNickname().contentEquals(mojangData.name())) {
                    // User changed nickname, update DB
                    user.setLastNickname(mojangData.name());

                    plugin.getDatabaseProvider().updateUser(user);
                }

                return new PreLoginResult(PreLoginState.FORCE_ONLINE, null, user);
            }
        }

        return offline(username);
    }

    /**
     * Pillage: an offline login, unless the name contains a word from forbidden-usernames.txt. This covers offline
     * rows that already exist; a new one is refused before it is inserted (see checkAndValidateByName). The row is
     * kept, so taking the word off the list lets the player in again.
     */
    private PreLoginResult offline(String username) {
        if (plugin.forbiddenUsername(username)) {
            plugin.getLogger().info("Refused the offline name %s, it contains a forbidden word".formatted(username));
            return new PreLoginResult(PreLoginState.DENIED, plugin.getMessages().getMessage("kick-forbidden-username"), null);
        }
        return new PreLoginResult(PreLoginState.FORCE_OFFLINE, null, null);
    }

    private PreLoginResult handleProfileConflict(User conflicting, User conflicted) {
        return switch (ProfileConflictResolutionStrategy.valueOf(plugin.getConfiguration().get(ConfigurationKeys.PROFILE_CONFLICT_RESOLUTION_STRATEGY))) {
            case BLOCK -> new PreLoginResult(PreLoginState.DENIED, plugin.getMessages().getMessage("kick-name-mismatch",
                    "%nickname%", conflicting.getLastNickname()
            ), null);
            case USE_OFFLINE -> new PreLoginResult(PreLoginState.FORCE_OFFLINE, null, null);
            case OVERWRITE -> {
                plugin.getDatabaseProvider().deleteUser(conflicted);
                conflicting.setLastNickname(conflicted.getLastNickname());
                plugin.getDatabaseProvider().updateUser(conflicting);
                yield new PreLoginResult(PreLoginState.FORCE_ONLINE, null, conflicting);
            }
        };

    }

    /**
     * Checks and validates a user by their username.
     *
     * @param username  The username of the user.
     * @param premiumUser The premium user.
     * @param generate  True if a new user should be generated if the user doesn't exist, false otherwise.
     * @param ip        The IP address of the user.
     * @return The validated user, or null if the user doesn't exist and {@code generate} is false.
     * @throws InvalidCommandArgument If the username is invalid or there are other validation issues.
     */
    private User checkAndValidateByName(String username, @Nullable PremiumUser premiumUser, boolean generate, InetAddress ip) throws InvalidCommandArgument {
        // Get the user by the name not case-sensitively
        var user = plugin.getDatabaseProvider().getByName(username);

        if (user != null) {
            // Check for casing mismatch
            if (!user.getLastNickname().contentEquals(username)) {
                throw new InvalidCommandArgument(plugin.getMessages().getMessage("kick-invalid-case-username",
                        "%username%", user.getLastNickname()
                ));
            }
        } else if (generate) {
            // Pillage: unreliable premium data (a fallback API returned another name) must not register anyone,
            // neither as premium nor as offline under the premium UUID. Ask the player to retry.
            if (premiumUser != null && !premiumUser.reliable()) {
                plugin.getLogger().warn("The premium data for %s is not reliable, refusing the login instead of registering it".formatted(username));
                throw new InvalidCommandArgument(plugin.getMessages().getMessage("kick-premium-error-undefined"));
            }

            var minLength = plugin.getConfiguration().get(ConfigurationKeys.MINIMUM_USERNAME_LENGTH);
            if (username.length() < minLength) {
                throw new InvalidCommandArgument(plugin.getMessages().getMessage("kick-short-username",
                        "%length%", String.valueOf(minLength)
                ));
            }

            // Pillage: everyone behind a listed relay shares its address, so counting accounts on it means nothing.
            var ipLimit = plugin.getConfiguration().get(ConfigurationKeys.IP_LIMIT);
            if (ipLimit > 0 && !plugin.relayedAddress(ip.getHostAddress())) {
                var ipCount = plugin.getDatabaseProvider().getByIP(ip.getHostAddress()).size(); // Ideally, this should be a count query, but I'm too lazy to implement that and the performance impact is negligible.

                if (ipCount >= ipLimit) {
                    throw new InvalidCommandArgument(plugin.getMessages().getMessage("kick-ip-limit",
                            "%limit%", String.valueOf(ipLimit)
                    ));
                }
            }

            // Pillage: only a row that is really registered as premium may take the premium UUID; every other
            // row (auto-register off included) gets the offline UUID, and the conflict check below uses that UUID.
            var registerPremium = premiumUser != null && premiumUser.reliable() && plugin.getConfiguration().get(ConfigurationKeys.AUTO_REGISTER);

            // Pillage: a new offline name may not contain a word from forbidden-usernames.txt; refuse it before the
            // row is inserted. Existing offline rows are refused in offline(); premium names are not checked.
            if (!registerPremium && plugin.forbiddenUsername(username)) {
                plugin.getLogger().info("Refused to register the offline name %s, it contains a forbidden word".formatted(username));
                throw new InvalidCommandArgument(plugin.getMessages().getMessage("kick-forbidden-username"));
            }
            var newID = plugin.generateNewUUID(
                    username,
                    registerPremium ? premiumUser.uuid() : null
            );

            var conflictingUser = plugin.getDatabaseProvider().getByUUID(newID);

            if (conflictingUser != null) {
                throw new InvalidCommandArgument(plugin.getMessages().getMessage("kick-occupied-username",
                        "%username%", conflictingUser.getLastNickname()
                ));
            }

            if (registerPremium) { // Pillage: same condition as above, computed once
                if (!premiumUser.name().contentEquals(username)) {
                    throw new InvalidCommandArgument(plugin.getMessages().getMessage("kick-invalid-case-username",
                            "%username%", premiumUser.name()
                    ));
                }
                user = new AuthenticUser(
                        newID,
                        premiumUser.uuid(),
                        null,
                        username,
                        Timestamp.valueOf(LocalDateTime.now()),
                        Timestamp.valueOf(LocalDateTime.now()),
                        null,
                        ip.getHostAddress(),
                        null,
                        null,
                        null
                );
            } else {
                if (premiumUser != null && !premiumUser.reliable()) {
                    plugin.getLogger().warn("The premium data for %s is not reliable, the user may not have the same name capitalization as the premium one. It is not safe to auto-register this user. Switching to offline registration!".formatted(username));
                }
                user = new AuthenticUser(
                        newID,
                        null,
                        null,
                        username,
                        Timestamp.valueOf(LocalDateTime.now()),
                        Timestamp.valueOf(LocalDateTime.now()),
                        null,
                        ip.getHostAddress(),
                        null,
                        null,
                        null
                );
            }

            plugin.getDatabaseProvider().insertUser(user);
        } else return null;

        return user;
    }

    protected BiHolder<Boolean, S> chooseServer(P player, @Nullable String ip, @Nullable User user) {
        var id = platformHandle.getUUIDForPlayer(player);
        var fromFloodgate = plugin.fromFloodgate(id);

        var sessionTime = Duration.ofSeconds(plugin.getConfiguration().get(ConfigurationKeys.SESSION_TIMEOUT));

        if (fromFloodgate) {
            user = null;
        } else if (user == null) {
            user = plugin.getDatabaseProvider().getByUUID(id);
        }

        if (ip == null) {
            ip = platformHandle.getIP(player);
        }

        if (fromFloodgate || user.autoLoginEnabled() || sessionHolds(user, ip, sessionTime)) {
            return new BiHolder<>(true, plugin.getServerHandler().chooseLobbyServer(user, player, true, false));
        } else {
            return new BiHolder<>(false, plugin.getServerHandler().chooseLimboServer(user, player));
        }
    }

    /**
     * Pillage: a saved session is trusted by address, and everyone behind a listed relay shares its address: honouring
     * one there would let any relayed player walk into any account that last logged in through the relay, with no
     * password. Behind a relay every login asks for the password, whatever session-timeout says.
     */
    private boolean sessionHolds(User user, String ip, @Nullable Duration sessionTime) {
        return sessionTime != null
                && user.getLastAuthentication() != null
                && ip.equals(user.getIp())
                && !plugin.relayedAddress(ip)
                && user.getLastAuthentication().toLocalDateTime().plus(sessionTime).isAfter(LocalDateTime.now());
    }
}
