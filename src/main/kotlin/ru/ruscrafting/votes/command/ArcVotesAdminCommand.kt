package ru.ruscrafting.votes.command

import net.kyori.adventure.text.Component
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import ru.ruscrafting.votes.live.VoteLiveConfiguration
import ru.ruscrafting.votes.reload.ArcVotesReloader
import ru.ruscrafting.votes.reload.ArcVotesReloadResult

class ArcVotesAdminCommand(
    private val live: () -> VoteLiveConfiguration,
    private val reloader: ArcVotesReloader,
    private val debugSnapshot: () -> String,
) : CommandExecutor, TabCompleter {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (args.getOrNull(1).equals("debug", ignoreCase = true)) return true
        when (args.firstOrNull()?.lowercase()) {
            "debug" -> {
                if (sender.isLocalConsole() && args.size == 1) sender.sendMessage(debugSnapshot())
                return true
            }
            "admin" -> {
                if (canView(sender) && args.size == 1) showOverview(sender)
                return true
            }
            null -> if (canView(sender)) {
                showOverview(sender)
                return true
            }
        }
        val runtime = live()
        if (!sender.hasPermission(RELOAD_PERMISSION)) {
            sender.sendMessage(runtime.locale.render("commands.no-permission", sender))
            return true
        }
        if (args.size != 1 || !args[0].equals("reload", ignoreCase = true)) {
            sender.sendMessage(runtime.locale.render("commands.reload-help", sender))
            return true
        }

        val reload = runCatching(reloader::reload).getOrElse {
            java.util.concurrent.CompletableFuture.completedFuture(ArcVotesReloadResult.Failed)
        }
        reload.thenAccept { result -> when (result) {
            ArcVotesReloadResult.Applied -> {
                // The reloader publishes before returning Applied, so render with the fresh locale.
                sender.sendMessage(live().locale.render("commands.reload-success", sender))
            }
            ArcVotesReloadResult.Busy -> sender.sendMessage(runtime.locale.render("commands.reload-busy", sender))
            ArcVotesReloadResult.Failed -> sender.sendMessage(runtime.locale.render("commands.reload-failed", sender))
            is ArcVotesReloadResult.RestartRequired -> sender.sendMessage(
                runtime.locale.render(
                    "commands.reload-restart-required",
                    sender,
                    mapOf("fields" to Component.text(safeRestartFields(result.fields))),
                ),
            )
        } }
        return true
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>,
    ): List<String> = if (args.size == 1) buildList {
        addAll(overviewCommands(sender))
        if (sender.hasPermission(RELOAD_PERMISSION)) add("reload")
    }.filter { it.startsWith(args[0], ignoreCase = true) } else emptyList()

    internal fun overviewCommands(sender: CommandSender): List<String> = buildList {
        if (canView(sender)) add("admin")
        if (sender.isLocalConsole()) add("debug")
    }

    internal fun canView(sender: CommandSender): Boolean = sender.isLocalConsole() ||
        sender is Player && sender.isOnline && sender.hasPermission(STATUS_PERMISSION)

    private fun CommandSender.isLocalConsole() = this is ConsoleCommandSender && this !is RemoteConsoleCommandSender

    private fun showOverview(sender: CommandSender) {
        val runtime = live()
        fun line(key: String) = sender.sendMessage(runtime.locale.render("commands.admin-$key", sender))
        when {
            runtime.dailyStatus == null -> line("links")
            !runtime.settings.reward.enabled -> line("history")
            runtime.rewardsReady -> line("rewards")
            else -> line("blocked")
        }
        if (sender.hasPermission("arcvotes.use")) {
            if (sender.hasPermission(STATUS_PERMISSION)) line("status-hint")
            if (runtime.dailyStatus != null && sender.hasPermission(INSPECT_PERMISSION)) line("check-hint")
        }
        if (sender.hasPermission(RELOAD_PERMISSION)) line("reload-hint")
    }

    private fun safeRestartFields(fields: List<String>): String = fields
        .asSequence()
        .filter(RESTART_FIELD_IDS::contains)
        .distinct()
        .joinToString(", ")
        .takeIf(String::isNotBlank)
        ?.let { ": $it" }
        .orEmpty()

    internal companion object {
        const val STATUS_PERMISSION = "arcvotes.admin.status"
        const val INSPECT_PERMISSION = "arcvotes.admin.inspect"
        private const val RELOAD_PERMISSION = "arcvotes.admin.reload"

        private val RESTART_FIELD_IDS = setOf(
            "server-id",
            "mysql",
            "http.bind-address",
            "http.port",
            "http.worker-threads",
            "http.queue-capacity",
        )
    }
}
