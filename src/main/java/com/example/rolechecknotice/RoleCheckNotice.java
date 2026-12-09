package com.example.rolechecknotice;

import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.dependencies.jda.api.JDA;
import github.scarsz.discordsrv.dependencies.jda.api.JDABuilder;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Guild;
import github.scarsz.discordsrv.dependencies.jda.api.exceptions.ErrorResponseException;
import github.scarsz.discordsrv.dependencies.jda.api.requests.ErrorResponse;
import github.scarsz.discordsrv.dependencies.jda.api.requests.GatewayIntent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Stream;

public final class RoleCheckNotice extends JavaPlugin implements Listener, TabExecutor {

    private static final String PERMISSION = "rolecheck.admin";
    private static final String USAGE = "/rolecheck <reload|test <player>>";
    private static final String PREFIX = "[RoleCheckNotice] ";
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private volatile JDA jda;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Bukkit.getPluginManager().registerEvents(this, this);
        PluginCommand command = getCommand("rolecheck");
        if (command != null) {
            command.setExecutor(this);
            command.setTabCompleter(this);
        }
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                connect();
            } catch (Exception e) {
                getLogger().warning("Discord Bot に接続できませんでした。機能を一時停止します: " + e.getMessage());
            }
        });
    }

    @Override
    public void onDisable() {
        Bukkit.getScheduler().cancelTasks(this);
        disconnect();
    }

    private synchronized void connect() throws Exception {
        String token = getConfig().getString("discord-bot-token", "");
        if (token.isBlank() || token.equals("YOUR_BOT_TOKEN_HERE")) {
            throw new IllegalStateException("discord-bot-token が未設定です");
        }
        jda = JDABuilder.createLight(token, EnumSet.of(GatewayIntent.GUILD_MEMBERS)).build();
    }

    private synchronized void disconnect() {
        JDA old = jda;
        jda = null;
        if (old != null) {
            old.shutdown();
        }
    }

    private boolean isBotReady() {
        JDA j = jda;
        return j != null && j.getStatus() == JDA.Status.CONNECTED;
    }

    private String msg(String key) {
        return getConfig().getString("messages." + key, "");
    }

    private void send(CommandSender target, String miniMessage) {
        if (!miniMessage.isEmpty()) {
            target.sendMessage(MM.deserialize(miniMessage));
        }
    }

    private void runSync(Runnable task) {
        if (isEnabled()) {
            Bukkit.getScheduler().runTask(this, task);
        }
    }

    private void notifyLater(Player player, String key, long delayTicks) {
        String text = msg(key);
        if (text.isEmpty() || !isEnabled()) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.isOnline()) {
                send(player, text.replace("{player}", player.getName()));
            }
        }, Math.max(0L, delayTicks));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        check(event.getPlayer(), getConfig().getLong("notice-delay-ticks", 40L), null);
    }

    /** 参加時と /rolecheck test の共通判定ロジック。feedback は null 可（メインスレッドで呼ばれる）。 */
    private void check(Player player, long delayTicks, Consumer<String> feedback) {
        Consumer<String> report = text -> {
            if (feedback != null) {
                runSync(() -> feedback.accept(text));
            }
        };
        JDA j = jda;
        if (j == null || j.getStatus() != JDA.Status.CONNECTED) {
            report.accept("Botが未接続のため判定できません");
            return;
        }
        var linkManager = DiscordSRV.getPlugin().getAccountLinkManager();
        if (linkManager == null) {
            report.accept("DiscordSRV のアカウント連携が未初期化です");
            return;
        }
        String discordId = linkManager.getDiscordId(player.getUniqueId());
        if (discordId == null) {
            report.accept("未連携");
            notifyLater(player, "unlinked-notice", delayTicks);
            return;
        }
        Guild guild = findGuild(j);
        if (guild == null) {
            report.accept("Discordサーバー(guild-id)が見つかりません");
            return;
        }
        String roleId = getConfig().getString("required-role-id", "");
        guild.retrieveMemberById(discordId).queue(member -> {
            boolean hasRole = member.getRoles().stream().anyMatch(role -> role.getId().equals(roleId));
            if (hasRole) {
                report.accept("連携済み・ロール所持OK");
            } else {
                report.accept("連携済み・ロール未所持のため通知送信");
                notifyLater(player, "minecraft-notice", delayTicks);
            }
        }, error -> {
            if (error instanceof ErrorResponseException e && e.getErrorResponse() == ErrorResponse.UNKNOWN_MEMBER) {
                report.accept("Discordサーバー未参加");
            } else {
                getLogger().warning("メンバー取得に失敗: " + error.getMessage());
                report.accept("メンバー取得に失敗しました（コンソール参照）");
            }
        });
    }

    private Guild findGuild(JDA j) {
        try {
            return j.getGuildById(getConfig().getString("guild-id", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void reload(CommandSender sender) {
        reloadConfig();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            boolean ok;
            try {
                disconnect();
                connect();
                ok = true;
            } catch (Exception e) {
                getLogger().severe("JDAの再接続に失敗しました: " + e.getMessage());
                ok = false;
            }
            String key = ok ? "reload-success" : "reload-failed";
            runSync(() -> send(sender, msg(key)));
        });
    }

    private void test(CommandSender sender, String name) {
        if (!isBotReady()) {
            sender.sendMessage(PREFIX + "Botが未接続のためテストできません");
            return;
        }
        Player target = Bukkit.getPlayerExact(name);
        if (target == null) {
            sender.sendMessage(PREFIX + "プレイヤー " + name + " はオフラインか存在しません");
            return;
        }
        check(target, 0L, result -> sender.sendMessage(PREFIX + target.getName() + ": " + result));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            send(sender, msg("no-permission"));
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("reload")) {
            reload(sender);
            return true;
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("test")) {
            test(sender, args[1]);
            return true;
        }
        sender.sendMessage(PREFIX + USAGE);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            return List.of();
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return Stream.of("reload", "test").filter(s -> s.startsWith(prefix)).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("test")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return Bukkit.getOnlinePlayers().stream().map(Player::getName)
                    .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
        }
        return List.of();
    }
}
