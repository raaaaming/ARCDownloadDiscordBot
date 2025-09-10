package kr.raming

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.event.interaction.GuildChatInputCommandInteractionCreateEvent
import dev.kord.core.on
import dev.kord.rest.builder.interaction.integer
import dev.kord.rest.builder.interaction.string
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.copyTo
import kotlinx.coroutines.*
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

fun main(): Unit = runBlocking {
    // ==== 환경변수/설정 ====
    val port = 8080
    val host = "localhost"
    val baseUrl = System.getenv("BASE_URL") ?: "http://localhost:$port"
    val secret = System.getenv("DOWNLOAD_SECRET") ?: "TeamArcadiaDownloadLinkDiscordBotLink"
    val allowHosts: Set<String> =
        (System.getenv("DOWNLOAD_ALLOW_HOSTS") ?: "github.com,*.githubusercontent.com,github-releases.githubusercontent.com,drive.google.com,drive.usercontent.google.com")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    val discordToken = "" // ?: error("DISCORD_TOKEN missing")
    val devGuildId = Snowflake("943737308002283551") // 개발 중엔 길드 등록 권장

    // ==== 공용 유틸 ====
    fun b64url(s: String) = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(s.toByteArray(StandardCharsets.UTF_8))

    fun b64urlDecode(s: String) = String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8)

    fun hmacSha256Url(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val raw = mac.doFinal(data.toByteArray(StandardCharsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null || a.length != b.length) return false
        var r = 0
        for (i in a.indices) r = r or (a[i].code xor b[i].code)
        return r == 0
    }

    // ==== Ktor 서버 (다운로드 프록시) ====
    val httpClient = HttpClient(CIO) {
        engine {
            requestTimeout = 0 // 대용량 스트리밍: 무제한(필요 시 적절히 조정)
        }
        expectSuccess = false
    }

    val server = embeddedServer(Netty, port = port, host = host) {
        routing {
            get("/ping") { call.respondText("ok") }

            // /dl?u=<b64url(target)> & exp=<epochSec> & sig=<hmac> [&name=...]
            get("/dl") {
                val u = call.request.queryParameters["u"] ?: return@get call.respondText(
                    "missing u", status = HttpStatusCode.BadRequest
                )
                val expStr = call.request.queryParameters["exp"] ?: return@get call.respondText(
                    "missing exp", status = HttpStatusCode.BadRequest
                )
                val sig = call.request.queryParameters["sig"] ?: return@get call.respondText(
                    "missing sig", status = HttpStatusCode.BadRequest
                )
                val name = call.request.queryParameters["name"]

                val now = Instant.now().epochSecond
                val exp = expStr.toLongOrNull()
                    ?: return@get call.respondText("bad exp", status = HttpStatusCode.BadRequest)
                if (exp < now) return@get call.respondText("link expired", status = HttpStatusCode.Gone)

                val expected = hmacSha256Url(secret, "$u.$exp")
                if (!constantTimeEquals(expected, sig))
                    return@get call.respondText("bad signature", status = HttpStatusCode.Forbidden)

                val target = b64urlDecode(u)
                val url = URL(target)
                if (!allowHosts.contains(url.host))
                    return@get call.respondText("host not allowed", status = HttpStatusCode.Forbidden)

                val range = call.request.headers[HttpHeaders.Range]

                // 원본으로 요청(HEAD 생략 가능). 바로 GET 스트리밍
                val upstream: HttpResponse = httpClient.request(target) {
                    method = HttpMethod.Get
                    if (range != null) header(HttpHeaders.Range, range)
                }

                // 원본 상태/헤더를 그대로 전달(가능한 범위)
                call.response.status(upstream.status)
                val ct = upstream.headers[HttpHeaders.ContentType] ?: "application/octet-stream"
                val cl = upstream.headers[HttpHeaders.ContentLength]
                val acceptRanges = upstream.headers[HttpHeaders.AcceptRanges]
                val contentRange = upstream.headers[HttpHeaders.ContentRange]
                val etag = upstream.headers[HttpHeaders.ETag]
                val lastModified = upstream.headers[HttpHeaders.LastModified]

                call.response.headers.append(HttpHeaders.ContentType, ct, safeOnly = false)
                if (cl != null) call.response.headers.append(HttpHeaders.ContentLength, cl)
                if (acceptRanges != null) call.response.headers.append(HttpHeaders.AcceptRanges, acceptRanges)
                if (contentRange != null) call.response.headers.append(HttpHeaders.ContentRange, contentRange)
                if (etag != null) call.response.headers.append(HttpHeaders.ETag, etag)
                if (lastModified != null) call.response.headers.append(HttpHeaders.LastModified, lastModified)
                call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=0, no-store")

                // 다운로드 파일명 강제
                val filename = name?.takeIf { it.isNotBlank() }
                    ?: url.path.substringAfterLast('/').ifBlank { "download.bin" }
                call.response.headers.append(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, filename).toString()
                )

                // 스트리밍(무버퍼 파이프)
                call.respondBytesWriter(contentType = null, status = upstream.status) {
                    upstream.bodyAsChannel().copyTo(this)
                }
            }
        }
    }.start(wait = false)

    // ==== Kord 봇 (Slash /sign) ====
    val kord = Kord(discordToken)

    // (선택) 개발 중엔 길드 커맨드로 등록 → 즉시 반영. 글로벌은 캐시 전파에 시간이 걸립니다.
    if (devGuildId != null) {
        kord.createGuildChatInputCommand(devGuildId, "sign", "서명된 다운로드 링크 생성") {
            string("target_url", "원본 파일 URL(허용 도메인만)") { required = true }
            integer("minutes", "유효 시간(분)") { required = true }
            string("filename", "다운로드 파일명(선택)") { required = false }
        }
    } else {
        kord.createGlobalChatInputCommand("sign", "서명된 다운로드 링크 생성") {
            string("target_url", "원본 파일 URL(허용 도메인만)") { required = true }
            integer("minutes", "유효 시간(분)") { required = true }
            string("filename", "다운로드 파일명(선택)") { required = false }
        }
    }

    kord.on<GuildChatInputCommandInteractionCreateEvent> {
        if (interaction.command.rootName != "sign") return@on

        val targetUrl = interaction.command.strings["target_url"]!!.trim()
        val minutes = interaction.command.integers["minutes"] ?: 60L
        val filename = interaction.command.strings["filename"]?.takeIf { it.isNotBlank() }

        // 허용 호스트 사전 점검(서명 전에 가볍게)
        val h = try { URL(targetUrl).host } catch (_: Exception) { null }
        if (h == null || !allowHosts.contains(h)) {
            val resp = interaction.deferEphemeralResponse()   // 에페메럴 응답 핸들
            resp.respond { content = "허용되지 않은 호스트입니다: `$h`" }
            return@on
        }

        val exp = Instant.now().epochSecond + minutes * 60
        val u = b64url(targetUrl)
        val sig = hmacSha256Url(secret, "$u.$exp")

        val nameParam = filename?.let { "&name=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
        val signedUrl = "$baseUrl/dl?u=$u&exp=$exp&sig=$sig$nameParam"

        // 에페메럴로 사용자에게만 보여주기
        val resp = interaction.deferEphemeralResponse()
        resp.respond { content = "서명 링크:\n$signedUrl\n\n만료: ${minutes}분" }
    }

    println("HTTP: $baseUrl  |  Discord bot: logged in")
    kord.login {}   // 코루틴 블로킹
    server.stop()
}