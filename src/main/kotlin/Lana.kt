package kr.raming

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.event.interaction.GuildChatInputCommandInteractionCreateEvent
import dev.kord.core.on
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val discordToken = "" // ?: error("DISCORD_TOKEN missing")
    val devGuildId = Snowflake("943737308002283551") // 개발 중엔 길드 등록 권장

    val kord = Kord(discordToken)

    kord.createGuildChatInputCommand(devGuildId, "", "") {

    }

    kord.on<GuildChatInputCommandInteractionCreateEvent> {
        when (interaction.command.rootName) {
            "1" -> {

            }
            "2" -> {

            }
        }
    }

    kord.login {}
}