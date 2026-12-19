package ru.ruscrafting.votes.command

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.command.BlockCommandSender
import org.bukkit.entity.Player
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import java.util.logging.Logger
import ru.arc.config.ConfigManager
import ru.ruscrafting.votes.config.ArcVotesSettings
import ru.ruscrafting.votes.live.VoteLiveConfiguration
import ru.ruscrafting.votes.reload.ArcVotesReloader
import ru.ruscrafting.votes.reload.ArcVotesReloadResult
import ru.ruscrafting.votes.text.VoteLocale
import java.nio.file.Files

class ArcVotesAdminCommandTest : StringSpec({
    afterTest { ConfigManager.clear() }

    "both roots and aliases restrict snapshots before lookups and only suggest permitted actions" {
        val root = Files.createTempDirectory("arcvotes-overview")
        val settings = ArcVotesSettings.load(root) { null }
        val locale = VoteLocale(root, { "ru" }, { false })
        val runtime = VoteLiveConfiguration(settings, locale, null, null, null, false, false)
        val command = mockk<Command>()
        var reads = 0
        var diagnostics = 0
        fun live() = runtime.also { reads++ }
        val admin = ArcVotesAdminCommand(::live, ArcVotesReloader { error("unexpected reload") }) {
            diagnostics++
            "ARCVOTES_DEBUG version=test"
        }
        val vote = VoteCommand(::live, LifecycleTaskScope(TestTaskScheduler()), Logger.getAnonymousLogger(), admin)
        val op = mockk<Player>(relaxed = true)
        val user = mockk<Player>(relaxed = true)
        val offline = mockk<Player>(relaxed = true)
        val console = mockk<ConsoleCommandSender>(relaxed = true)
        val remote = mockk<RemoteConsoleCommandSender>(relaxed = true)
        val block = mockk<BlockCommandSender>(relaxed = true)
        every { op.isOnline } returns true
        every { user.isOnline } returns true
        every { op.isOp } returns true
        for (sender in listOf(op, offline, remote, block, console)) {
            every { sender.hasPermission(any<String>()) } returns true
        }
        for (sender in listOf(op, user, offline, remote, block, console)) {
            val messages = mutableListOf<String>()
            every { sender.sendMessage(any<Component>()) } answers {
                messages += PlainTextComponentSerializer.plainText().serialize(firstArg())
            }
            every { sender.sendMessage(any<String>()) } answers { messages += firstArg<String>() }
            for (rootName in listOf("vote", "votes", "golos", "arcvotes")) {
                fun execute(vararg args: String) = if (rootName == "arcvotes") admin.onCommand(sender, command, rootName, args)
                    else vote.onCommand(sender, command, rootName, args)
                fun complete(vararg args: String) = if (rootName == "arcvotes") admin.onTabComplete(sender, command, rootName, args)
                    else vote.onTabComplete(sender, command, rootName, args)
                messages.clear()
                val before = reads
                val snapshots = diagnostics
                complete("").contains("admin") shouldBe (sender === op || sender === console)
                complete("De") shouldBe if (sender === console) listOf("debug") else emptyList()
                complete("debug", "") shouldBe emptyList()
                complete("admin", "de") shouldBe emptyList()
                execute("DeBuG", "reload") shouldBe true
                execute("admin", "debug") shouldBe true
                execute("help", "debug") shouldBe true
                execute("DeBuG") shouldBe true
                reads shouldBe before
                diagnostics shouldBe snapshots + if (sender === console) 1 else 0
                messages shouldBe if (sender === console) listOf("ARCVOTES_DEBUG version=test") else emptyList()
                messages.clear()
                execute("AdMiN") shouldBe true
                if (sender === op || sender === console) {
                    messages.first() shouldBe "Голоса · Доступны только ссылки для голосования."
                    messages.any { "/arcvotes reload" in it } shouldBe true
                    messages.none { "/vote check" in it || "debug" in it } shouldBe true
                } else {
                    reads shouldBe before
                    messages shouldBe emptyList()
                }
            }
        }
        every { op.hasPermission("arcvotes.admin.reload") } returns false
        val hints = mutableListOf<Component>()
        every { op.sendMessage(any<Component>()) } answers { hints += firstArg<Component>() }
        vote.onCommand(op, command, "vote", arrayOf("admin")) shouldBe true
        hints.map { PlainTextComponentSerializer.plainText().serialize(it) }.none { "reload" in it } shouldBe true
        hints.clear()
        every { op.hasPermission("arcvotes.use") } returns false
        admin.onCommand(op, command, "arcvotes", arrayOf("admin")) shouldBe true
        hints.size shouldBe 1
    }

    "reload maps every safe outcome through the current locale" {
        val root = Files.createTempDirectory("arcvotes-admin-command")
        val settings = ArcVotesSettings.load(root) { null }
        val locale = VoteLocale(root, { settings.defaultLocale }, { settings.useClientLocale })
        val runtime = VoteLiveConfiguration(
            settings = settings,
            locale = locale,
            dailyStatus = null,
            ingress = null,
            rewardDepositor = null,
            vaultReady = false,
            redisEconomyReady = false,
        )
        val sender = mockk<CommandSender>(relaxed = true)
        val command = mockk<Command>(relaxed = true)
        val messages = mutableListOf<Component>()
        every { sender.hasPermission("arcvotes.admin.reload") } returns true
        every { sender.sendMessage(any<Component>()) } answers { messages += firstArg<Component>() }

        fun execute(result: ArcVotesReloadResult): String {
            messages.clear()
            val admin = ArcVotesAdminCommand({ runtime }, ArcVotesReloader { java.util.concurrent.CompletableFuture.completedFuture(result) }) { error("unexpected debug") }
            admin.onCommand(sender, command, "arcvotes", arrayOf("reload")) shouldBe true
            return PlainTextComponentSerializer.plainText().serialize(messages.single())
        }

        execute(ArcVotesReloadResult.Applied) shouldBe "Голоса · Настройки голосований обновлены."
        execute(ArcVotesReloadResult.Busy) shouldBe "Голоса · Обновление уже выполняется."
        execute(ArcVotesReloadResult.Failed) shouldBe "Голоса · Настройки не обновлены."
        execute(ArcVotesReloadResult.RestartRequired(listOf("http.port", "secret-value"))) shouldBe
            "Голоса · Перезапуск нужен: http.port."
    }

    "reload command denies unauthorized callers and exposes no other action" {
        val root = Files.createTempDirectory("arcvotes-admin-help")
        val settings = ArcVotesSettings.load(root) { null }
        val locale = VoteLocale(root, { settings.defaultLocale }, { settings.useClientLocale })
        val runtime = VoteLiveConfiguration(settings, locale, null, null, null, false, false)
        val sender = mockk<CommandSender>(relaxed = true)
        val command = mockk<Command>(relaxed = true)
        val messages = mutableListOf<Component>()
        every { sender.sendMessage(any<Component>()) } answers { messages += firstArg<Component>() }
        every { sender.hasPermission("arcvotes.admin.reload") } returns false
        val admin = ArcVotesAdminCommand({ runtime }, ArcVotesReloader { java.util.concurrent.CompletableFuture.completedFuture(ArcVotesReloadResult.Applied) }) { error("unexpected debug") }

        admin.onCommand(sender, command, "arcvotes", arrayOf("reload")) shouldBe true
        PlainTextComponentSerializer.plainText().serialize(messages.single()) shouldBe "Голоса · Недостаточно прав."
        admin.onTabComplete(sender, command, "arcvotes", arrayOf("")) shouldBe emptyList()

        messages.clear()
        every { sender.hasPermission("arcvotes.admin.reload") } returns true
        admin.onCommand(sender, command, "arcvotes", arrayOf("status")) shouldBe true
        PlainTextComponentSerializer.plainText().serialize(messages.single()) shouldBe
            "Голоса · Использование: /arcvotes reload"
        admin.onTabComplete(sender, command, "arcvotes", arrayOf("re")) shouldBe listOf("reload")
    }
})
