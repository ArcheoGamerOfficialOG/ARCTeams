package dev.arcsmp.arcteams;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class ArcTeams extends JavaPlugin implements Listener, TabExecutor {

    private static final class Team {
        String name;
        UUID owner;
        final Set<UUID> admins = new HashSet<>();
        final Map<UUID, String> members = new LinkedHashMap<>(); // includes owner and admins
        boolean friendlyFire;
        Location home;
    }

    private record Invite(String teamKey, long expiresAt) {}

    private final Map<String, Team> teams = new LinkedHashMap<>();       // key = lowercase name
    private final Map<UUID, String> playerTeam = new HashMap<>();         // player -> team key
    private final Map<UUID, Invite> invites = new HashMap<>();
    private final Set<UUID> teamChatMode = new HashSet<>();
    private final Map<UUID, Long> homeCooldowns = new HashMap<>();

    private File dataFile;
    private int maxMembers;
    private int inviteSeconds;
    private int homeCooldownSeconds;
    private boolean defaultFriendlyFire;

    // ---------- Lifecycle ----------

    @Override
    public void onEnable() {
        saveDefaultConfig();
        readConfig();
        dataFile = new File(getDataFolder(), "teams.yml");
        loadTeams();
        getServer().getPluginManager().registerEvents(this, this);
        for (String cmd : List.of("team", "teamchat")) {
            var c = getCommand(cmd);
            if (c != null) {
                c.setExecutor(this);
                c.setTabCompleter(this);
            }
        }
    }

    @Override
    public void onDisable() {
        saveTeams();
    }

    private void readConfig() {
        maxMembers = Math.max(2, getConfig().getInt("max-members", 10));
        inviteSeconds = Math.max(5, getConfig().getInt("invite-expire-seconds", 60));
        homeCooldownSeconds = Math.max(0, getConfig().getInt("home-cooldown-seconds", 10));
        defaultFriendlyFire = getConfig().getBoolean("default-friendly-fire", false);
    }

    // ---------- Storage ----------

    private void loadTeams() {
        teams.clear();
        playerTeam.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration yc = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection sec = yc.getConfigurationSection("teams");
        if (sec == null) return;
        for (String key : sec.getKeys(false)) {
            ConfigurationSection t = sec.getConfigurationSection(key);
            if (t == null) continue;
            try {
                Team team = new Team();
                team.name = t.getString("name", key);
                team.owner = UUID.fromString(t.getString("owner", ""));
                for (String a : t.getStringList("admins")) team.admins.add(UUID.fromString(a));
                ConfigurationSection m = t.getConfigurationSection("members");
                if (m != null) {
                    for (String u : m.getKeys(false)) team.members.put(UUID.fromString(u), m.getString(u, "?"));
                }
                team.friendlyFire = t.getBoolean("friendly-fire", false);
                if (t.contains("home.world")) {
                    World w = Bukkit.getWorld(t.getString("home.world", ""));
                    if (w != null) {
                        team.home = new Location(w, t.getDouble("home.x"), t.getDouble("home.y"), t.getDouble("home.z"),
                                (float) t.getDouble("home.yaw"), (float) t.getDouble("home.pitch"));
                    }
                }
                teams.put(key, team);
                for (UUID u : team.members.keySet()) playerTeam.put(u, key);
            } catch (IllegalArgumentException ex) {
                getLogger().warning("Skipping broken team entry '" + key + "' in teams.yml");
            }
        }
    }

    private void saveTeams() {
        YamlConfiguration yc = new YamlConfiguration();
        for (Map.Entry<String, Team> en : teams.entrySet()) {
            Team t = en.getValue();
            String base = "teams." + en.getKey();
            yc.set(base + ".name", t.name);
            yc.set(base + ".owner", t.owner.toString());
            List<String> admins = new ArrayList<>();
            for (UUID a : t.admins) admins.add(a.toString());
            yc.set(base + ".admins", admins);
            for (Map.Entry<UUID, String> m : t.members.entrySet()) {
                yc.set(base + ".members." + m.getKey(), m.getValue());
            }
            yc.set(base + ".friendly-fire", t.friendlyFire);
            if (t.home != null && t.home.getWorld() != null) {
                yc.set(base + ".home.world", t.home.getWorld().getName());
                yc.set(base + ".home.x", t.home.getX());
                yc.set(base + ".home.y", t.home.getY());
                yc.set(base + ".home.z", t.home.getZ());
                yc.set(base + ".home.yaw", (double) t.home.getYaw());
                yc.set(base + ".home.pitch", (double) t.home.getPitch());
            }
        }
        try {
            getDataFolder().mkdirs();
            yc.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Could not save teams.yml: " + ex.getMessage());
        }
    }

    // ---------- Helpers ----------

    private Team teamOf(UUID u) {
        String key = playerTeam.get(u);
        return key == null ? null : teams.get(key);
    }

    private Team teamOf(Player p) {
        return teamOf(p.getUniqueId());
    }

    private boolean isOwner(Team t, Player p) {
        return t.owner.equals(p.getUniqueId());
    }

    private boolean isStaff(Team t, Player p) {
        return isOwner(t, p) || t.admins.contains(p.getUniqueId());
    }

    private void ok(CommandSender s, String m) {
        s.sendMessage(Component.text(m, NamedTextColor.GREEN));
    }

    private void err(CommandSender s, String m) {
        s.sendMessage(Component.text(m, NamedTextColor.RED));
    }

    private void info(CommandSender s, String m) {
        s.sendMessage(Component.text(m, NamedTextColor.YELLOW));
    }

    private void broadcastTeam(Team t, Component c) {
        for (UUID u : t.members.keySet()) {
            Player p = Bukkit.getPlayer(u);
            if (p != null) p.sendMessage(c);
        }
    }

    private UUID memberByName(Team t, String name) {
        for (Map.Entry<UUID, String> m : t.members.entrySet()) {
            if (m.getValue().equalsIgnoreCase(name)) return m.getKey();
        }
        return null;
    }

    private void removeMember(Team t, UUID u) {
        t.members.remove(u);
        t.admins.remove(u);
        playerTeam.remove(u);
        teamChatMode.remove(u);
    }

    private void sendTeamChat(Team t, Player from, String message) {
        Component line = Component.text("[Team] ", NamedTextColor.GREEN)
                .append(Component.text(from.getName() + ": ", NamedTextColor.GRAY))
                .append(Component.text(message, NamedTextColor.WHITE));
        broadcastTeam(t, line);
        getLogger().info("[TeamChat " + t.name + "] " + from.getName() + ": " + message);
    }

    // ---------- Events ----------

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Team t = teamOf(p);
        if (t != null && !p.getName().equals(t.members.get(p.getUniqueId()))) {
            t.members.put(p.getUniqueId(), p.getName());
            saveTeams();
        }
    }

    @EventHandler
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        if (!teamChatMode.contains(p.getUniqueId())) return;
        Team t = teamOf(p);
        if (t == null) {
            teamChatMode.remove(p.getUniqueId());
            return;
        }
        e.setCancelled(true);
        sendTeamChat(t, p, PlainTextComponentSerializer.plainText().serialize(e.message()));
    }

    @EventHandler(ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;
        Player attacker = null;
        if (e.getDamager() instanceof Player direct) {
            attacker = direct;
        } else if (e.getDamager() instanceof Projectile proj && proj.getShooter() instanceof Player shooter) {
            attacker = shooter;
        }
        if (attacker == null || attacker.equals(victim)) return;
        Team a = teamOf(attacker);
        Team v = teamOf(victim);
        if (a != null && a == v && !a.friendlyFire) {
            e.setCancelled(true);
            attacker.sendActionBar(Component.text("Friendly fire is off for your team.", NamedTextColor.RED));
        }
    }

    // ---------- Commands ----------

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (c.getName().equalsIgnoreCase("teamchat")) {
            if (!(s instanceof Player p)) {
                s.sendMessage("Players only.");
                return true;
            }
            Team t = teamOf(p);
            if (t == null) {
                err(s, "You are not in a team.");
                return true;
            }
            if (a.length == 0) {
                toggleChat(p);
            } else {
                sendTeamChat(t, p, String.join(" ", a));
            }
            return true;
        }

        if (a.length == 0) {
            help(s);
            return true;
        }
        String sub = a[0].toLowerCase();

        if (sub.equals("forcedisband")) {
            if (!s.hasPermission("arcteams.admin")) {
                err(s, "No permission.");
                return true;
            }
            if (a.length < 2) {
                err(s, "Usage: /team forcedisband <team>");
                return true;
            }
            Team t = teams.get(a[1].toLowerCase());
            if (t == null) {
                err(s, "No such team.");
                return true;
            }
            disband(t, "An admin disbanded your team.");
            ok(s, "Team " + t.name + " disbanded.");
            return true;
        }
        if (sub.equals("list")) {
            listTeams(s);
            return true;
        }
        if (sub.equals("help")) {
            help(s);
            return true;
        }

        if (!(s instanceof Player p)) {
            s.sendMessage("Players only (except /team list and /team forcedisband).");
            return true;
        }

        switch (sub) {
            case "create" -> create(p, a);
            case "disband" -> {
                Team t = teamOf(p);
                if (t == null) err(p, "You are not in a team.");
                else if (!isOwner(t, p)) err(p, "Only the team owner can disband it.");
                else {
                    String name = t.name;
                    disband(t, "Your team was disbanded by the owner.");
                    ok(p, "Team " + name + " disbanded.");
                }
            }
            case "invite" -> invite(p, a);
            case "accept" -> accept(p, a);
            case "deny" -> {
                if (invites.remove(p.getUniqueId()) != null) info(p, "Invite declined.");
                else err(p, "You have no pending invite.");
            }
            case "leave" -> leave(p);
            case "kick" -> kick(p, a);
            case "promote", "demote" -> rank(p, a, sub.equals("promote"));
            case "transfer" -> transfer(p, a);
            case "info" -> teamInfo(p, a);
            case "chat" -> {
                if (teamOf(p) == null) err(p, "You are not in a team.");
                else toggleChat(p);
            }
            case "sethome" -> setHome(p);
            case "home" -> home(p);
            case "ff", "friendlyfire" -> toggleFf(p);
            default -> help(s);
        }
        return true;
    }

    private void help(CommandSender s) {
        info(s, "ARCTeams commands:");
        String[] lines = {
                "/team create <name>  - make a team",
                "/team invite <player>  - invite someone (owner/admin)",
                "/team accept | deny  - answer an invite",
                "/team leave  - leave your team",
                "/team info [team]  - view a team",
                "/team list  - all teams",
                "/team chat or /tc [msg]  - team chat",
                "/team sethome | home  - team home",
                "/team ff  - toggle friendly fire (owner/admin)",
                "/team kick <player>  - remove a member (owner/admin)",
                "/team promote | demote <player>  - owner only",
                "/team transfer <player>  - give ownership",
                "/team disband  - delete your team (owner)"
        };
        for (String l : lines) s.sendMessage(Component.text(l, NamedTextColor.GRAY));
    }

    private void create(Player p, String[] a) {
        if (teamOf(p) != null) {
            err(p, "You are already in a team. Leave it first.");
            return;
        }
        if (a.length < 2 || !a[1].matches("[A-Za-z0-9_]{3,16}")) {
            err(p, "Usage: /team create <name>  (3-16 letters, numbers or _)");
            return;
        }
        String key = a[1].toLowerCase();
        if (teams.containsKey(key)) {
            err(p, "That team name is taken.");
            return;
        }
        Team t = new Team();
        t.name = a[1];
        t.owner = p.getUniqueId();
        t.friendlyFire = defaultFriendlyFire;
        t.members.put(p.getUniqueId(), p.getName());
        teams.put(key, t);
        playerTeam.put(p.getUniqueId(), key);
        saveTeams();
        ok(p, "Team " + t.name + " created! Invite players with /team invite <player>.");
    }

    private void disband(Team t, String reason) {
        broadcastTeam(t, Component.text(reason, NamedTextColor.RED));
        for (UUID u : new ArrayList<>(t.members.keySet())) removeMember(t, u);
        teams.remove(t.name.toLowerCase());
        saveTeams();
    }

    private void invite(Player p, String[] a) {
        Team t = teamOf(p);
        if (t == null) { err(p, "You are not in a team."); return; }
        if (!isStaff(t, p)) { err(p, "Only the owner or admins can invite."); return; }
        if (a.length < 2) { err(p, "Usage: /team invite <player>"); return; }
        Player target = getServer().getPlayerExact(a[1]);
        if (target == null) { err(p, "That player is not online."); return; }
        if (target.equals(p)) { err(p, "You can't invite yourself."); return; }
        if (teamOf(target) != null) { err(p, target.getName() + " is already in a team."); return; }
        if (t.members.size() >= maxMembers) { err(p, "Your team is full (" + maxMembers + " players)."); return; }

        invites.put(target.getUniqueId(), new Invite(t.name.toLowerCase(), System.currentTimeMillis() + inviteSeconds * 1000L));
        ok(p, "Invited " + target.getName() + ". The invite lasts " + inviteSeconds + " seconds.");
        target.sendMessage(Component.text(p.getName() + " invited you to team " + t.name + ". ", NamedTextColor.GOLD)
                .append(Component.text("[Accept]", NamedTextColor.GREEN).clickEvent(ClickEvent.runCommand("/team accept")))
                .append(Component.text(" "))
                .append(Component.text("[Deny]", NamedTextColor.RED).clickEvent(ClickEvent.runCommand("/team deny"))));
    }

    private void accept(Player p, String[] a) {
        if (teamOf(p) != null) { err(p, "You are already in a team."); return; }
        Invite inv = invites.get(p.getUniqueId());
        if (inv == null || inv.expiresAt() < System.currentTimeMillis()) {
            invites.remove(p.getUniqueId());
            err(p, "You have no valid invite (it may have expired).");
            return;
        }
        Team t = teams.get(inv.teamKey());
        invites.remove(p.getUniqueId());
        if (t == null) { err(p, "That team no longer exists."); return; }
        if (t.members.size() >= maxMembers) { err(p, "That team is full."); return; }
        t.members.put(p.getUniqueId(), p.getName());
        playerTeam.put(p.getUniqueId(), inv.teamKey());
        saveTeams();
        broadcastTeam(t, Component.text(p.getName() + " joined the team!", NamedTextColor.GREEN));
    }

    private void leave(Player p) {
        Team t = teamOf(p);
        if (t == null) { err(p, "You are not in a team."); return; }
        if (isOwner(t, p)) {
            err(p, "You own this team. Use /team transfer <player> or /team disband.");
            return;
        }
        removeMember(t, p.getUniqueId());
        saveTeams();
        info(p, "You left team " + t.name + ".");
        broadcastTeam(t, Component.text(p.getName() + " left the team.", NamedTextColor.YELLOW));
    }

    private void kick(Player p, String[] a) {
        Team t = teamOf(p);
        if (t == null) { err(p, "You are not in a team."); return; }
        if (!isStaff(t, p)) { err(p, "Only the owner or admins can kick."); return; }
        if (a.length < 2) { err(p, "Usage: /team kick <player>"); return; }
        UUID target = memberByName(t, a[1]);
        if (target == null) { err(p, "That player is not in your team."); return; }
        if (target.equals(t.owner)) { err(p, "You can't kick the owner."); return; }
        if (t.admins.contains(target) && !isOwner(t, p)) { err(p, "Only the owner can kick admins."); return; }
        String name = t.members.get(target);
        removeMember(t, target);
        saveTeams();
        Player tp = Bukkit.getPlayer(target);
        if (tp != null) tp.sendMessage(Component.text("You were kicked from team " + t.name + ".", NamedTextColor.RED));
        broadcastTeam(t, Component.text(name + " was kicked from the team.", NamedTextColor.YELLOW));
        ok(p, "Kicked " + name + ".");
    }

    private void rank(Player p, String[] a, boolean promote) {
        Team t = teamOf(p);
        if (t == null) { err(p, "You are not in a team."); return; }
        if (!isOwner(t, p)) { err(p, "Only the owner can change ranks."); return; }
        if (a.length < 2) { err(p, "Usage: /team " + (promote ? "promote" : "demote") + " <player>"); return; }
        UUID target = memberByName(t, a[1]);
        if (target == null) { err(p, "That player is not in your team."); return; }
        if (target.equals(t.owner)) { err(p, "The owner can't be changed."); return; }
        String name = t.members.get(target);
        if (promote) {
            if (!t.admins.add(target)) { err(p, name + " is already an admin."); return; }
            broadcastTeam(t, Component.text(name + " was promoted to admin.", NamedTextColor.GREEN));
        } else {
            if (!t.admins.remove(target)) { err(p, name + " is not an admin."); return; }
            broadcastTeam(t, Component.text(name + " was demoted to member.", NamedTextColor.YELLOW));
        }
        saveTeams();
    }

    private void transfer(Player p, String[] a) {
        Team t = teamOf(p);
        if (t == null) { err(p, "You are not in a team."); return; }
        if (!isOwner(t, p)) { err(p, "Only the owner can transfer ownership."); return; }
        if (a.length < 2) { err(p, "Usage: /team transfer <player>"); return; }
        UUID target = memberByName(t, a[1]);
        if (target == null) { err(p, "That player is not in your team."); return; }
        if (target.equals(t.owner)) { err(p, "You already own this team."); return; }
        t.admins.remove(target);
        t.admins.add(t.owner);
        t.owner = target;
        saveTeams();
        broadcastTeam(t, Component.text(t.members.get(target) + " is now the team owner.", NamedTextColor.GOLD));
    }

    private void teamInfo(Player p, String[] a) {
        Team t = a.length >= 2 ? teams.get(a[1].toLowerCase()) : teamOf(p);
        if (t == null) { err(p, a.length >= 2 ? "No such team." : "You are not in a team."); return; }
        info(p, "Team " + t.name + " (" + t.members.size() + "/" + maxMembers + ")");
        for (Map.Entry<UUID, String> m : t.members.entrySet()) {
            boolean online = Bukkit.getPlayer(m.getKey()) != null;
            String role = m.getKey().equals(t.owner) ? "Owner" : t.admins.contains(m.getKey()) ? "Admin" : "Member";
            p.sendMessage(Component.text(" - " + m.getValue() + " [" + role + "]", online ? NamedTextColor.GREEN : NamedTextColor.GRAY));
        }
        p.sendMessage(Component.text("Friendly fire: " + (t.friendlyFire ? "ON" : "OFF")
                + "   Home: " + (t.home != null ? "set" : "not set"), NamedTextColor.GRAY));
    }

    private void listTeams(CommandSender s) {
        if (teams.isEmpty()) {
            info(s, "There are no teams yet.");
            return;
        }
        info(s, "Teams (" + teams.size() + "):");
        for (Team t : teams.values()) {
            s.sendMessage(Component.text(" - " + t.name + " (" + t.members.size() + " players)", NamedTextColor.GRAY));
        }
    }

    private void toggleChat(Player p) {
        if (teamChatMode.remove(p.getUniqueId())) info(p, "Team chat OFF. You are talking in public chat.");
        else {
            teamChatMode.add(p.getUniqueId());
            info(p, "Team chat ON. Your messages only go to your team.");
        }
    }

    private void setHome(Player p) {
        Team t = teamOf(p);
        if (t == null) { err(p, "You are not in a team."); return; }
        if (!isStaff(t, p)) { err(p, "Only the owner or admins can set the team home."); return; }
        t.home = p.getLocation().clone();
        saveTeams();
        broadcastTeam(t, Component.text(p.getName() + " set the team home.", NamedTextColor.GREEN));
    }

    private void home(Player p) {
        Team t = teamOf(p);
        if (t == null) { err(p, "You are not in a team."); return; }
        if (t.home == null || t.home.getWorld() == null) { err(p, "Your team has no home. Use /team sethome."); return; }
        long now = System.currentTimeMillis();
        Long until = homeCooldowns.get(p.getUniqueId());
        if (until != null && until > now) {
            err(p, "Wait " + ((until - now) / 1000 + 1) + "s before using /team home again.");
            return;
        }
        homeCooldowns.put(p.getUniqueId(), now + homeCooldownSeconds * 1000L);
        p.teleport(t.home);
        ok(p, "Teleported to team home.");
    }

    private void toggleFf(Player p) {
        Team t = teamOf(p);
        if (t == null) { err(p, "You are not in a team."); return; }
        if (!isStaff(t, p)) { err(p, "Only the owner or admins can change friendly fire."); return; }
        t.friendlyFire = !t.friendlyFire;
        saveTeams();
        broadcastTeam(t, Component.text("Friendly fire is now " + (t.friendlyFire ? "ON" : "OFF") + ".",
                t.friendlyFire ? NamedTextColor.RED : NamedTextColor.GREEN));
    }

    // ---------- Tab completion ----------

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        List<String> out = new ArrayList<>();
        if (c.getName().equalsIgnoreCase("teamchat")) return out;

        if (a.length == 1) {
            out.addAll(List.of("create", "disband", "invite", "accept", "deny", "leave", "kick", "promote", "demote",
                    "transfer", "info", "list", "chat", "sethome", "home", "ff", "help"));
            if (s.hasPermission("arcteams.admin")) out.add("forcedisband");
        } else if (a.length == 2 && s instanceof Player p) {
            String sub = a[0].toLowerCase();
            Team mine = teamOf(p);
            switch (sub) {
                case "invite" -> getServer().getOnlinePlayers().forEach(o -> {
                    if (teamOf(o) == null) out.add(o.getName());
                });
                case "kick", "promote", "demote", "transfer" -> {
                    if (mine != null) out.addAll(mine.members.values());
                }
                case "info", "forcedisband" -> teams.values().forEach(t -> out.add(t.name));
                default -> { }
            }
        } else if (a.length == 2 && a[0].equalsIgnoreCase("forcedisband")) {
            teams.values().forEach(t -> out.add(t.name));
        }
        String prefix = a[a.length - 1].toLowerCase();
        out.removeIf(x -> !x.toLowerCase().startsWith(prefix));
        return out;
    }
}
