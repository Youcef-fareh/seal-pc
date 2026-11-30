package com.junkfood.seal.desktop

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

// ── WP2: Error classification ────────────────────────────────────────────────

enum class YtDlpFailureKind {
    RATE_LIMITED, BOT_CHECK, SIGN_IN_REQUIRED, FORMAT_UNAVAILABLE,
    JS_CHALLENGE, COOKIE_FILE_IO, NETWORK, UNKNOWN
}

data class YtDlpFailure(val kind: YtDlpFailureKind, val headline: String)

/** Classify yt-dlp output lines into a typed failure.
 *  Chooses the first ERROR: line that is NOT the Errno-9/save_cookies line as headline.
 *  COOKIE_FILE_IO is only returned when that is the ONLY error seen. */
internal fun classifyYtDlpFailure(outputLines: List<String>): YtDlpFailure {
    if (outputLines.isEmpty()) return YtDlpFailure(YtDlpFailureKind.UNKNOWN, "")

    val normalized = outputLines.map { it.lowercase() }

    // Collect all ERROR: lines
    val errorLines = outputLines.filter { it.lowercase().contains("error:") }
    val cookieErrLines = errorLines.filter {
        "bad file descriptor" in it.lowercase() && "save_cookies" in it.lowercase()
    }
    val realErrorLines = errorLines.filter { it !in cookieErrLines }

    // Pick the headline: first real error line; fall back to first error line
    val headline = (realErrorLines.firstOrNull() ?: errorLines.firstOrNull() ?: "").trim()

    // Classify based on content of all output
    val allText = normalized.joinToString("\n")
    return when {
        "http error 429" in allText || "too many requests" in allText ->
            YtDlpFailure(YtDlpFailureKind.RATE_LIMITED, headline)
        "sign in to confirm you" in allText && "not a bot" in allText ->
            YtDlpFailure(YtDlpFailureKind.BOT_CHECK, headline)
        ("sign in" in allText || "age" in allText || "private video" in allText || "members-only" in allText) && realErrorLines.isNotEmpty() ->
            YtDlpFailure(YtDlpFailureKind.SIGN_IN_REQUIRED, headline)
        "requested format is not available" in allText ->
            YtDlpFailure(YtDlpFailureKind.FORMAT_UNAVAILABLE, headline)
        "n challenge" in allText || "javascript runtime" in allText ->
            YtDlpFailure(YtDlpFailureKind.JS_CHALLENGE, headline)
        cookieErrLines.isNotEmpty() && realErrorLines.isEmpty() ->
            YtDlpFailure(YtDlpFailureKind.COOKIE_FILE_IO, cookieErrLines.first().trim())
        else -> YtDlpFailure(YtDlpFailureKind.UNKNOWN, headline)
    }
}

/** Returns a short, user-visible hint sentence for each failure kind. */
internal fun ytDlpFailureHint(kind: YtDlpFailureKind): String = when (kind) {
    YtDlpFailureKind.RATE_LIMITED -> "YouTube rate-limited subtitle requests (429). The subtitle download will be retried automatically."
    YtDlpFailureKind.BOT_CHECK -> "YouTube is asking for a bot verification. Update yt-dlp, or import your browser cookies."
    YtDlpFailureKind.SIGN_IN_REQUIRED -> "This video requires sign-in (age-restricted, private, or members-only). Import your cookies.txt."
    YtDlpFailureKind.FORMAT_UNAVAILABLE -> "The requested format or quality is not available for this video."
    YtDlpFailureKind.JS_CHALLENGE -> "Some formats may be missing because the JavaScript challenge solver failed. Update yt-dlp."
    YtDlpFailureKind.COOKIE_FILE_IO -> "A cookie file I/O error occurred (Errno 9). Each download now gets its own cookie copy."
    YtDlpFailureKind.NETWORK -> "A network error occurred. Check your connection or proxy settings."
    YtDlpFailureKind.UNKNOWN -> "yt-dlp reported an error. See the diagnostics log for details."
}

// ── WP6: Audio track model ────────────────────────────────────────────────────

data class AudioTrack(
    val language: String,
    val label: String,
    val isOriginal: Boolean,
    val isAutoDub: Boolean,
    val formatIds: List<String>,
)

/** Extract distinct audio tracks from the loaded [VideoDetails].
 *  Requires formats with a non-blank `language` field. */
internal fun audioTracks(formats: List<VideoFormat>): List<AudioTrack> {
    val audioOnlyFormats = formats.filter { !it.hasVideo() && it.hasAudio() && !it.language.isNullOrBlank() }
    // Group by language tag
    return audioOnlyFormats
        .groupBy { it.language!! }
        .map { (lang, fmts) ->
            val firstNote = fmts.firstNotNullOfOrNull { it.format_note?.lowercase() }
            val isOriginal = firstNote == null || "original" in (firstNote)
            val isAutoDub = firstNote != null && ("dubbed-auto" in firstNote || "auto-dub" in firstNote || "dubbed" in firstNote)
            val humanLabel = when {
                isOriginal -> "$lang (original)"
                isAutoDub -> "$lang (auto-dub)"
                else -> "$lang (dubbed)"
            }
            AudioTrack(
                language = lang,
                label = humanLabel,
                isOriginal = isOriginal,
                isAutoDub = isAutoDub,
                formatIds = fmts.mapNotNull { it.format_id },
            )
        }
        .sortedWith(compareByDescending<AudioTrack> { it.isOriginal }.thenBy { it.language })
}

/** Build a yt-dlp format selector string with optional audio-language preference. */
internal fun videoFormatSelectorWithAudio(maxHeight: Int?, audioLanguage: String?): String {
    // Validate language code before embedding in the selector argument
    require(audioLanguage == null || isValidAudioLanguage(audioLanguage)) {
        "Audio language code is invalid: $audioLanguage"
    }
    val heightFilter = maxHeight?.let { "[height<=$it]" }.orEmpty()
    return if (audioLanguage == null) {
        "(bestvideo[ext=mp4]$heightFilter+bestaudio[ext=m4a])/" +
            "(bestvideo$heightFilter+bestaudio)/" +
            "best[ext=mp4]$heightFilter/best$heightFilter"
    } else {
        // language-preferred selector cascading to original audio
        "(bestvideo[ext=mp4]$heightFilter+bestaudio[language^=$audioLanguage][ext=m4a])/" +
            "(bestvideo$heightFilter+bestaudio[language^=$audioLanguage])/" +
            "(bestvideo[ext=mp4]$heightFilter+bestaudio[ext=m4a])/" +
            "(bestvideo$heightFilter+bestaudio)/" +
            "best[ext=mp4]$heightFilter/best$heightFilter"
    }
}

/** Strict BCP-47-ish validation for audio language codes placed in format selectors. */
internal fun isValidAudioLanguage(code: String): Boolean =
    Regex("""^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$""").matches(code)

// ── WP3: Subtitle planning ────────────────────────────────────────────────────

/** Maximum translated languages fetched per job in a single Pass 2 run. */
internal const val TRANSLATED_LANG_CAP = 5

/** Subtitle pass plan produced by [planSubtitlePasses]. */
internal data class SubtitlePassPlan(
    /** Language codes that are "safe" – fetched together with media in Pass 1. */
    val safeLangs: List<String>,
    /** Language codes that are "translated" – fetched in a separate serialised Pass 2. */
    val translatedLangs: List<String>,
    /** True when the "all" expansion was capped to [TRANSLATED_LANG_CAP]. */
    val translatedCapped: Boolean,
)

/** Determine which requested languages are "safe" vs "translated" for a given video.
 *
 * Safe = manual subtitles keys + original-language auto-captions (keys ending in `-orig`
 * or matching the video's own [videoLanguage]).
 * Translated = auto-caption keys for other languages.
 *
 * When [requestedLanguages] is "all", translated langs are capped to [TRANSLATED_LANG_CAP].
 */
internal fun planSubtitlePasses(
    requestedLanguages: String,
    subtitleKeys: Set<String>,        // from metadata.subtitles keys
    autoCaptionKeys: Set<String>,     // from metadata.automatic_captions keys
    videoLanguage: String?,           // from metadata.language
    source: String,                   // "off" | "manual" | "auto" | "both"
): SubtitlePassPlan {
    if (source == "off") return SubtitlePassPlan(emptyList(), emptyList(), false)

    val langs = requestedLanguages.split(',').map(String::trim).filter(String::isNotEmpty)
    val expandAll = langs.size == 1 && langs[0].equals("all", ignoreCase = true)

    // Determine which keys are "original" auto-captions
    fun isOriginalAutoCaption(key: String): Boolean {
        if (key.endsWith("-orig", ignoreCase = true)) return true
        if (!videoLanguage.isNullOrBlank() && key.equals(videoLanguage, ignoreCase = true)) return true
        return false
    }

    // All manual subtitle codes
    val manualCodes = if (source == "manual" || source == "both") subtitleKeys else emptySet()
    // All auto-caption codes
    val autoCodes = if (source == "auto" || source == "both") autoCaptionKeys else emptySet()

    // The "safe" languages: manual + original auto-captions
    val safeAuto = autoCodes.filter(::isOriginalAutoCaption).toSet()
    val allSafeCodes = manualCodes + safeAuto

    // Translated = auto codes that are NOT original
    val allTranslatedCodes = autoCodes - safeAuto

    fun filterRequested(available: Set<String>, requested: List<String>): List<String> {
        if (expandAll) return available.sorted()
        return requested.filter { req ->
            available.any { key -> key.equals(req, ignoreCase = true) || key.startsWith("$req-", ignoreCase = true) }
        }
    }

    val safeLangs = if (expandAll) allSafeCodes.sorted()
                    else filterRequested(allSafeCodes, langs).ifEmpty {
                        // If nothing matched in safe, fall through – let yt-dlp handle it in Pass 1
                        langs
                    }
    var translatedLangs = filterRequested(allTranslatedCodes, if (expandAll) allTranslatedCodes.toList() else langs)
    val capped = expandAll && translatedLangs.size > TRANSLATED_LANG_CAP
    if (capped) translatedLangs = translatedLangs.take(TRANSLATED_LANG_CAP)

    return SubtitlePassPlan(safeLangs.distinct(), translatedLangs.distinct(), capped)
}

// ── Singleton serialised lock for Pass 2 (translated subs, app-wide) ─────────
internal val translatedSubtitleLock = Semaphore(1)

@Serializable
data class VideoDetails(
    val title: String = "",
    val uploader: String? = null,
    val extractor: String? = null,
    val extractor_key: String? = null,
    val duration: Double? = null,
    val formats: List<VideoFormat> = emptyList(),
    val language: String? = null,
    // Keys only – we don't parse subtitle content, just check which language codes exist.
    val subtitles: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    val automatic_captions: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
)

@Serializable
data class PlaylistDetails(
    val title: String = "",
    val uploader: String? = null,
    val entries: List<PlaylistEntry?> = emptyList(),
)

@Serializable
data class PlaylistEntry(
    val id: String? = null,
    val title: String? = null,
    val url: String? = null,
    val webpage_url: String? = null,
    val duration: Double? = null,
)

@Serializable
data class VideoFormat(
    val format_id: String? = null,
    val height: Int? = null,
    val vcodec: String? = null,
    val acodec: String? = null,
    val ext: String? = null,
    val fps: Double? = null,
    val tbr: Double? = null,
    val filesize: Long? = null,
    val filesize_approx: Long? = null,
    val abr: Double? = null,
    val language: String? = null,
    val format_note: String? = null,
) {
    fun hasVideo(): Boolean = !vcodec.isNullOrBlank() && vcodec != "none"

    fun hasAudio(): Boolean = !acodec.isNullOrBlank() && acodec != "none"

    fun estimatedSizeBytes(): Long? = (filesize ?: filesize_approx)?.takeIf { it > 0 }
}

class YtDlpClient(private val executable: String) {
    private val json = Json { ignoreUnknownKeys = true }
    private val ytDlpExecutable = resolveYtDlpExecutable(executable)
    private val ffmpegLocationArguments = bundledFfmpegLocationArguments()
    private val jsRuntimeArguments = bundledDenoArguments()

    fun version(): String = run(listOf("--version")).trim()

    fun fetchVideoDetails(url: String): VideoDetails {
        val validatedUrl = url.trim().also(::requireHttpUrl)
        val output =
            run(
                listOf(
                    "--quiet",
                    "--no-warnings",
                    "--no-playlist",
                    "--ignore-config",
                    "--socket-timeout",
                    "30",
                    "--dump-single-json",
                    "--skip-download",
                    validatedUrl,
                ),
            )
        return json.decodeFromString(output)
    }

    fun fetchPlaylistDetails(url: String): PlaylistDetails {
        val validatedUrl = url.trim().also(::requireHttpUrl)
        require(isYouTubePlaylistUrl(validatedUrl)) { "Enter a YouTube playlist URL." }
        val output =
            run(
                listOf(
                    "--quiet",
                    "--no-warnings",
                    "--yes-playlist",
                    "--flat-playlist",
                    "--ignore-config",
                    "--dump-single-json",
                    "--skip-download",
                    "--socket-timeout",
                    "30",
                    validatedUrl,
                ),
            )
        val playlist = json.decodeFromString<PlaylistDetails>(output)
        require(playlist.entries.isNotEmpty()) { "The playlist contains no available videos." }
        return playlist
    }

    fun download(
        url: String,
        outputDirectory: File,
        maxHeight: Int?,
        audioFormat: String?,
        audioQuality: String,
        control: DownloadControl = DownloadControl(),
        formatSelector: String? = null,
        outputTemplate: String = "%(title).200B [%(id)s].%(ext)s",
        rateLimit: String? = null,
        proxy: String? = null,
        writeThumbnail: Boolean = false,
        embedThumbnail: Boolean = false,
        embedMetadata: Boolean = false,
        embedChapters: Boolean = false,
        aria2cExecutable: String? = null,
        cookiesFile: String? = null,
        sponsorBlockCategories: List<String> = emptyList(),
        customArguments: String = "",
        subtitleSource: String = "off",
        subtitleLanguages: String = "en",
        embedSubtitles: Boolean = false,
        subtitleFormat: String = "srt",
        subtitlesOnly: Boolean = false,
        autoTranslatedSubtitles: Boolean = true,
        audioLanguage: String? = null,
        subtitlePassPlan: SubtitlePassPlan? = null,
        onProgress: (String) -> Unit,
        onSubtitleWarning: (String) -> Unit = {},
    ): SubtitleResult {
        val validatedUrl = url.trim().also(::requireHttpUrl)
        check(outputDirectory.mkdirs() || outputDirectory.isDirectory) { "Could not create the download folder." }
        require(isValidOutputTemplate(outputTemplate)) { "The output template contains unsupported placeholders." }

        // WP6: validate audio language before it goes into any argument
        val validatedAudioLang = audioLanguage?.takeIf { it.isNotBlank() }?.also {
            require(isValidAudioLanguage(it)) { "Audio language code is invalid: $it" }
        }

        val baseArgs =
            mutableListOf(
                "--newline",
                "--no-playlist",
                "--ignore-config",
                "--no-ignore-errors",
                "--socket-timeout",
                "30",
                "--retries",
                "10",
                "--fragment-retries",
                "infinite",
                "--continue",
                "--paths",
                outputDirectory.absolutePath,
                "-o",
                outputTemplate,
            )
        rateLimit?.takeIf { it.isNotBlank() }?.let {
            require(Regex("""^\d+(?:\.\d+)?[KMG]?$""", RegexOption.IGNORE_CASE).matches(it)) {
                "Enter a valid download speed limit, such as 1M or 500K."
            }
            baseArgs += listOf("--limit-rate", it)
        }
        proxy?.takeIf { it.isNotBlank() }?.let {
            require(isValidProxyUrl(it)) { "Enter a valid HTTP or SOCKS proxy URL." }
            baseArgs += listOf("--proxy", it)
        }
        val aria2cPath =
            aria2cExecutable?.trim()?.takeIf { it.isNotBlank() }?.also {
                require(isValidAria2cExecutable(it)) { "Select an existing aria2c executable." }
                baseArgs += listOf("--downloader", "aria2c", "--downloader-args", "aria2c:-x16 -k1M")
            }
        if (!subtitlesOnly && sponsorBlockCategories.isNotEmpty()) {
            require(isValidSponsorBlockCategories(sponsorBlockCategories)) {
                "Select supported SponsorBlock categories."
            }
            baseArgs += listOf("--sponsorblock-remove", sponsorBlockCategories.joinToString(","))
        }
        if (subtitlesOnly) {
            require(audioFormat == null) { "Subtitle-only downloads cannot use an audio format." }
        } else {
            if (writeThumbnail) baseArgs += "--write-thumbnail"
            if (embedThumbnail && audioFormat != null) baseArgs += "--embed-thumbnail"
            if (embedMetadata) baseArgs += "--embed-metadata"
            if (embedChapters) baseArgs += "--embed-chapters"

            if (audioFormat != null) {
                baseArgs += listOf("--extract-audio", "--audio-format", audioFormat)
                if (audioQuality.isNotBlank()) {
                    baseArgs += listOf("--audio-quality", audioQuality)
                }
            } else {
                val selector = when {
                    formatSelector != null -> formatSelector
                    validatedAudioLang != null -> videoFormatSelectorWithAudio(maxHeight, validatedAudioLang)
                    else -> videoFormatSelector(maxHeight)
                }
                baseArgs += listOf("--format", selector)
            }
        }

        val parsedCustomArguments = parseCustomYtDlpArguments(customArguments)
        val effectiveSubtitleSource =
            if (subtitlesOnly && subtitleSource == "off") "both" else subtitleSource
        validateSubtitleCustomArguments(effectiveSubtitleSource, parsedCustomArguments)

        // WP3: determine safe vs translated pass plan
        val plan = subtitlePassPlan ?: SubtitlePassPlan(
            safeLangs = if (effectiveSubtitleSource == "off") emptyList()
                        else subtitleLanguages.split(',').map(String::trim).filter(String::isNotEmpty),
            translatedLangs = emptyList(),
            translatedCapped = false,
        )

        // ── PASS 1: media + safe subtitles ───────────────────────────────────
        val pass1Args = baseArgs.toMutableList()
        if (subtitlesOnly) {
            val safeLangs = plan.safeLangs
            if (safeLangs.isEmpty()) {
                // No safe langs? Use all requested languages in pass1 for subtitle-only mode.
                pass1Args += subtitleOnlyDownloadArguments(
                    source = effectiveSubtitleSource,
                    languages = subtitleLanguages,
                    format = subtitleFormat,
                    autoTranslatedSubtitles = autoTranslatedSubtitles,
                )
            } else {
                pass1Args += subtitleOnlyDownloadArguments(
                    source = effectiveSubtitleSource,
                    languages = safeLangs.joinToString(","),
                    format = subtitleFormat,
                    autoTranslatedSubtitles = false, // safe pass: no translated
                )
            }
        } else {
            val safeLangStr = plan.safeLangs.joinToString(",").ifEmpty { subtitleLanguages }
            if (effectiveSubtitleSource != "off") {
                pass1Args += subtitleArguments(
                    source = effectiveSubtitleSource,
                    languages = safeLangStr,
                    embed = embedSubtitles && plan.translatedLangs.isEmpty(),
                    format = subtitleFormat,
                    audioOnly = audioFormat != null,
                    autoTranslatedSubtitles = false, // only safe/original langs in pass1
                )
                pass1Args += subtitleThrottleArguments(effectiveSubtitleSource)
            }
        }
        pass1Args += parsedCustomArguments

        var subtitleWarning: String? = null

        // WP1: per-job cookie copy
        val cookieTempPath: Path? = cookiesFile?.takeIf { it.isNotBlank() }?.let { src ->
            require(isNetscapeCookieFile(File(src))) { "Select a readable Netscape-format cookie file." }
            val tmp = Files.createTempFile("seal-cookies-", ".txt")
            Files.copy(Path.of(src), tmp, StandardCopyOption.REPLACE_EXISTING)
            tmp
        }

        try {
            if (cookieTempPath != null) {
                pass1Args += listOf("--cookies", cookieTempPath.toString())
            }
            pass1Args += validatedUrl

            val outputLines = mutableListOf<String>()
            try {
                run(
                    pass1Args,
                    onLine = { line ->
                        outputLines += line
                        onProgress(line)
                    },
                    captureOutput = false,
                    control = control,
                    extraPathDirectories = aria2cPath?.let { listOf(File(it).absoluteFile.parent) }.orEmpty(),
                )
            } catch (exception: IllegalStateException) {
                val failure = classifyYtDlpFailure(outputLines)
                if (failure.kind == YtDlpFailureKind.JS_CHALLENGE) {
                    onProgress("WARNING: ${ytDlpFailureHint(YtDlpFailureKind.JS_CHALLENGE)}")
                }
                // If a subtitle error caused non-zero exit but media may still be there, record warning
                if (!subtitlesOnly && effectiveSubtitleSource != "off"
                    && isSubtitleDownloadFailure(exception.message.orEmpty())) {
                    val hint = ytDlpFailureHint(failure.kind)
                    subtitleWarning = "${failure.headline.ifBlank { exception.message.orEmpty() }} — $hint"
                    onSubtitleWarning(subtitleWarning)
                    // Retry media-only without subtitle flags
                    val retryArgs = withoutSubtitleArguments(pass1Args)
                    run(
                        retryArgs,
                        onProgress,
                        captureOutput = false,
                        control = control,
                        extraPathDirectories = aria2cPath?.let { listOf(File(it).absoluteFile.parent) }.orEmpty(),
                    )
                } else {
                    // Surface classified headline to caller instead of raw yt-dlp output
                    val msg = if (failure.headline.isNotBlank()) {
                        "${failure.headline}\n${ytDlpFailureHint(failure.kind)}"
                    } else {
                        exception.message.orEmpty()
                    }
                    throw IllegalStateException(msg, exception)
                }
            }
        } finally {
            // WP1: always delete the per-job cookie copy
            cookieTempPath?.let { Files.deleteIfExists(it) }
        }

        // ── PASS 2: translated subtitles (serialised app-wide) ──────────────
        if (plan.translatedLangs.isNotEmpty() && !control.wasCancelled) {
            val pass2Result = runTranslatedSubtitlePass(
                url = validatedUrl,
                outputDirectory = outputDirectory,
                outputTemplate = outputTemplate,
                translatedLangs = plan.translatedLangs,
                subtitleFormat = subtitleFormat,
                cookiesFile = cookiesFile,
                proxy = proxy,
                control = control,
                onProgress = onProgress,
            )
            if (pass2Result != null) {
                // null means success; non-null is a warning message
                subtitleWarning = (subtitleWarning?.let { "$it\n" } ?: "") + pass2Result
                onSubtitleWarning(pass2Result)
            }
        }

        return if (subtitleWarning != null) {
            SubtitleResult.Warning(subtitleWarning!!)
        } else {
            SubtitleResult.Ok
        }
    }

    /** Run Pass 2: fetch translated subtitles under the app-wide serialised lock. */
    fun runTranslatedSubtitlePass(
        url: String,
        outputDirectory: File,
        outputTemplate: String,
        translatedLangs: List<String>,
        subtitleFormat: String,
        cookiesFile: String?,
        proxy: String?,
        control: DownloadControl,
        onProgress: (String) -> Unit,
        maxAttempts: Int = 3,
    ): String? {
        if (translatedLangs.isEmpty()) return null
        val langStr = translatedLangs.joinToString(",")
        val baseArgs = mutableListOf(
            "--skip-download",
            "--write-auto-subs",
            "--sub-langs", langStr,
            "--convert-subs", subtitleFormat,
            "--sleep-subtitles", "10",
            "--sleep-requests", "1",
            "--retries", "3",
            "--no-playlist",
            "--ignore-config",
            "--socket-timeout", "30",
            "--paths", outputDirectory.absolutePath,
            "-o", outputTemplate,
        )
        proxy?.takeIf { it.isNotBlank() }?.let {
            baseArgs += listOf("--proxy", it)
        }

        var lastWarning: String? = null
        val backoffSeconds = listOf(60L, 300L, 900L) // 1 min, 5 min, 15 min
        var attempt = 0
        translatedSubtitleLock.acquire()
        try {
            while (attempt < maxAttempts && !control.wasCancelled) {
                val cookieTempPath: Path? = cookiesFile?.takeIf { it.isNotBlank() }?.let { src ->
                    if (!isNetscapeCookieFile(File(src))) return@let null
                    val tmp = Files.createTempFile("seal-cookies-", ".txt")
                    Files.copy(Path.of(src), tmp, StandardCopyOption.REPLACE_EXISTING)
                    tmp
                }
                val args = baseArgs.toMutableList()
                if (cookieTempPath != null) args += listOf("--cookies", cookieTempPath.toString())
                args += url
                val outputLines = mutableListOf<String>()
                try {
                    run(
                        args,
                        onLine = { line ->
                            outputLines += line
                            onProgress(line)
                        },
                        captureOutput = false,
                        control = control,
                    )
                    return null // success
                } catch (_: DownloadCancelledException) {
                    return null
                } catch (_: DownloadPausedException) {
                    return null
                } catch (exception: IllegalStateException) {
                    val failure = classifyYtDlpFailure(outputLines)
                    lastWarning = "${failure.headline.ifBlank { exception.message.orEmpty() }} — ${ytDlpFailureHint(failure.kind)}"
                    if (failure.kind == YtDlpFailureKind.RATE_LIMITED && attempt < maxAttempts - 1) {
                        val waitSecs = backoffSeconds.getOrElse(attempt) { backoffSeconds.last() }
                        onProgress("WARNING: Translated subtitles rate-limited (429). Waiting ${waitSecs}s before retry (${attempt + 1}/$maxAttempts)…")
                        // Interruptible sleep honouring cancel
                        val deadline = System.currentTimeMillis() + waitSecs * 1000
                        while (System.currentTimeMillis() < deadline && !control.wasCancelled) {
                            Thread.sleep(500)
                        }
                    } else {
                        break
                    }
                } finally {
                    cookieTempPath?.let { Files.deleteIfExists(it) }
                }
                attempt++
            }
        } finally {
            translatedSubtitleLock.release()
        }
        return lastWarning ?: "Translated subtitles could not be downloaded."
    }

    private fun run(
        arguments: List<String>,
        onLine: (String) -> Unit = {},
        captureOutput: Boolean = true,
        control: DownloadControl? = null,
        extraPathDirectories: List<String> = emptyList(),
    ): String {
        val process =
            try {
                ProcessBuilder(listOf(ytDlpExecutable) + jsRuntimeArguments + ffmpegLocationArguments + arguments)
                    .apply {
                        if (extraPathDirectories.isNotEmpty()) {
                            val environment = environment()
                            environment["PATH"] =
                                (extraPathDirectories + environment["PATH"].orEmpty())
                                    .joinToString(File.pathSeparator)
                        }
                    }
                    .redirectErrorStream(true)
                    .start()
            } catch (exception: Exception) {
                throw IllegalStateException(
                    "Could not start yt-dlp. Install yt-dlp or select its executable in the app.",
                    exception,
                )
            }

        // Keep ALL lines for error classification; recentLines is a rolling tail for display.
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val recentLines = ArrayDeque<String>()
        control?.attach(process)
        val reader =
            thread(name = "yt-dlp-output-reader", isDaemon = true) {
                process.inputStream.bufferedReader().useLines { outputLines ->
                    outputLines.forEach { line ->
                        synchronized(lines) {
                            lines += line
                            recentLines.addLast(line)
                            if (recentLines.size > 8) recentLines.removeFirst()
                        }
                        onLine(line)
                    }
                }
            }

        try {
            process.waitFor()
        } finally {
            control?.detach(process)
        }
        reader.join()

        if (control?.wasCancelled == true) throw DownloadCancelledException()
        if (control?.wasPaused == true) throw DownloadPausedException()

        if (process.exitValue() != 0) {
            val allLines = synchronized(lines) { lines.toList() }
            val details = allLines.takeLast(8).joinToString("\n")
            throw IllegalStateException(details.ifBlank { "yt-dlp exited with code ${process.exitValue()}." })
        }

        return if (captureOutput) synchronized(lines) { lines.joinToString("\n") } else ""
    }
}

/** Result of a download call indicating whether subtitle side-pass had warnings. */
sealed class SubtitleResult {
    object Ok : SubtitleResult()
    data class Warning(val message: String) : SubtitleResult()
}

// ── WP5: yt-dlp freshness ─────────────────────────────────────────────────────

/** Returns true if the given yt-dlp version string (date-based, e.g. "2026.08.19") is older than [maxAgeDays]. */
internal fun isYtDlpVersionStale(version: String, maxAgeDays: Long = 30): Boolean {
    // yt-dlp versions are YYYY.MM.DD
    return runCatching {
        val date = LocalDate.parse(version.trim(), DateTimeFormatter.ofPattern("uuuu.MM.dd"))
        date.plusDays(maxAgeDays).isBefore(LocalDate.now())
    }.getOrDefault(false)
}

private val sponsorBlockCategories =
    setOf(
        "sponsor",
        "intro",
        "outro",
        "selfpromo",
        "preview",
        "filler",
        "interaction",
        "music_offtopic",
        "poi_highlight",
        "exclusive_access",
        "chapter",
    )

internal fun isValidSponsorBlockCategories(categories: List<String>): Boolean =
    categories.isNotEmpty() && categories.distinct().size == categories.size &&
        categories.all { it in sponsorBlockCategories }

internal fun parseCustomYtDlpArguments(template: String): List<String> {
    val valueOptions =
        setOf(
            "--format",
            "--merge-output-format",
            "--recode-video",
            "--audio-format",
            "--audio-quality",
            "--sub-langs",
            "--match-title",
            "--reject-title",
            "--date",
            "--dateafter",
            "--datebefore",
            "--min-filesize",
            "--max-filesize",
            "--playlist-items",
            "--extractor-args",
            "--compat-options",
        )
    val flagOptions = setOf("--write-subs", "--write-auto-subs", "--embed-subs")
    val lines = template.lineSequence().map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') }.toList()
    require(template.length <= 7000) { "Custom templates may contain at most 7000 characters." }
    require(lines.size <= 32) { "Custom templates may contain at most 32 arguments." }
    require(lines.all { it.length <= 1000 && it.none(Char::isISOControl) }) {
        "Custom template arguments contain unsupported control characters or exceed 1000 characters."
    }

    val result = mutableListOf<String>()
    var expectsValue = false
    lines.forEach { argument ->
        if (expectsValue) {
            require(!argument.startsWith("--") && argument.isNotBlank()) {
                "Each custom option that takes a value must be followed by its value on the next line."
            }
            result += argument
            expectsValue = false
            return@forEach
        }
        val option = argument.substringBefore('=')
        when {
            option in valueOptions && '=' in argument -> {
                require(argument.substringAfter('=').isNotBlank()) { "Custom option $option requires a value." }
                result += argument
            }
            option in valueOptions -> {
                result += option
                expectsValue = true
            }
            argument in flagOptions -> result += argument
            else -> throw IllegalArgumentException("Custom option is not allowed: $option")
        }
    }
    require(!expectsValue) { "The last custom option is missing its value." }
    return result
}

internal fun validateSubtitleCustomArguments(source: String, arguments: List<String>) {
    if (source == "off") return
    val subtitleOptions = setOf("--sub-langs", "--write-subs", "--write-auto-subs", "--embed-subs")
    require(arguments.none { it.substringBefore('=') in subtitleOptions }) {
        "Remove subtitle options from the advanced arguments while dedicated subtitle settings are enabled."
    }
}

internal fun isValidSubtitleLanguages(languages: String): Boolean {
    val values = languages.split(',').map(String::trim)
    return languages.length <= 200 && values.isNotEmpty() &&
        values.all { it.isNotEmpty() && Regex("""^[A-Za-z0-9_*.-]+$""").matches(it) } &&
        (values.size == 1 || values.none { it.equals("all", ignoreCase = true) })
}

internal fun subtitleArguments(
    source: String,
    languages: String,
    embed: Boolean,
    format: String,
    audioOnly: Boolean,
    autoTranslatedSubtitles: Boolean = true,
): List<String> {
    require(source in setOf("off", "manual", "auto", "both")) { "Choose a supported subtitle source." }
    if (source == "off") return emptyList()
    require(isValidSubtitleLanguages(languages)) {
        "Enter subtitle language codes such as en, ar, fr, or all."
    }
    require(format in setOf("srt", "vtt")) { "Choose SRT or WebVTT as the subtitle format." }

    return buildList {
        if (source == "manual" || source == "both") add("--write-subs")
        if (source == "auto" || source == "both") {
            add("--write-auto-subs")
            // Keep only the original-language automatic captions when translations are not wanted.
            if (!autoTranslatedSubtitles) {
                addAll(listOf("--extractor-args", "youtube:skip=translated_subs"))
            }
        }
        addAll(listOf("--sub-langs", languages.split(',').joinToString(",") { it.trim() }))
        if (embed && !audioOnly) add("--embed-subs")
        addAll(listOf("--convert-subs", format))
    }
}

internal fun subtitleOnlyDownloadArguments(
    source: String,
    languages: String,
    format: String,
    autoTranslatedSubtitles: Boolean = true,
): List<String> =
    listOf("--skip-download") +
        subtitleArguments(
            source = source,
            languages = languages,
            embed = false,
            format = format,
            audioOnly = false,
            autoTranslatedSubtitles = autoTranslatedSubtitles,
        ) +
        subtitleThrottleArguments(source)

internal fun isSubtitleDownloadFailure(message: String): Boolean {
    val normalized = message.lowercase()
    return "subtitle" in normalized &&
        ("error:" in normalized || "unable to" in normalized || "failed" in normalized)
}

internal fun withoutSubtitleArguments(arguments: List<String>): List<String> {
    val flags = setOf("--write-subs", "--write-auto-subs", "--embed-subs")
    val optionsWithValues =
        setOf("--sub-langs", "--convert-subs", "--sleep-requests", "--sleep-subtitles", "--retry-sleep")
    val result = mutableListOf<String>()
    var index = 0
    while (index < arguments.size) {
        when {
            arguments[index] in flags -> index++
            arguments[index] in optionsWithValues -> index += 2
            else -> result += arguments[index++]
        }
    }
    return result
}

internal fun subtitleThrottleArguments(source: String): List<String> =
    if (source == "off") {
        emptyList()
    } else {
        listOf(
            "--sleep-requests",
            "1",
            "--sleep-subtitles",
            "5",
            "--retry-sleep",
            "http:exp=2:60",
        )
    }

internal fun isNetscapeCookieFile(file: File): Boolean =
    file.isFile && file.canRead() && runCatching {
        file.useLines { lines ->
            lines.take(5).any { it.trim() in setOf("# Netscape HTTP Cookie File", "# HTTP Cookie File") }
        }
    }.getOrDefault(false)

internal fun isValidAria2cExecutable(executable: String): Boolean {
    val file = File(executable)
    return file.isFile && file.canRead() &&
        (file.name.equals("aria2c", ignoreCase = true) || file.name.equals("aria2c.exe", ignoreCase = true))
}

internal fun isYouTubePlaylistUrl(url: String): Boolean {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
    val host = uri.host?.lowercase().orEmpty()
    return uri.scheme?.lowercase() in setOf("http", "https") &&
        (host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be") &&
        uri.rawQuery.orEmpty().split('&')
            .any { it.substringBefore('=') == "list" && it.substringAfter('=', "").isNotBlank() }
}

internal fun isYouTubeVideoUrl(url: String): Boolean {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
    if (uri.scheme?.lowercase() !in setOf("http", "https")) return false
    val host = uri.host?.lowercase().orEmpty()
    val videoIdPattern = Regex("""^[A-Za-z0-9_-]{6,}$""")
    if (host == "youtu.be") return uri.path.orEmpty().removePrefix("/").let(videoIdPattern::matches)
    if (host != "youtube.com" && !host.endsWith(".youtube.com")) return false
    val path = uri.path.orEmpty()
    return when {
        path == "/watch" ->
            uri.rawQuery.orEmpty().split('&')
                .firstOrNull { it.substringBefore('=') == "v" }
                ?.substringAfter('=', "")
                ?.let(videoIdPattern::matches) == true
        path.startsWith("/shorts/") || path.startsWith("/embed/") || path.startsWith("/live/") ->
            path.substringAfterLast('/').let(videoIdPattern::matches)
        else -> false
    }
}

internal fun playlistEntryUrl(entry: PlaylistEntry): String? {
    entry.webpage_url?.takeIf(::isYouTubeVideoUrl)?.let { return it }
    entry.url?.takeIf(::isYouTubeVideoUrl)?.let { return it }
    val videoId =
        sequenceOf(entry.id, entry.url).filterNotNull()
            .firstOrNull { Regex("""^[A-Za-z0-9_-]{6,}$""").matches(it) } ?: return null
    return "https://www.youtube.com/watch?v=$videoId"
}

internal fun isValidOutputTemplate(template: String): Boolean {
    if (
        template.isBlank() || template.startsWith('/') || template.contains('\\') ||
        template.contains("..") || Regex("""^[A-Za-z]:|[:*?"<>|]""").containsMatchIn(template)
    ) return false
    val placeholderPattern = Regex("""%\(([^)]+)\)(?:\.\d+)?[B]?[sdif]?""")
    val withoutPlaceholders = placeholderPattern.replace(template, "")
    if ('%' in withoutPlaceholders) return false
    val allowed =
        setOf("title", "id", "uploader", "upload_date", "resolution", "ext", "extractor", "extractor_key")
    return placeholderPattern.findAll(template).all { it.groupValues[1] in allowed }
}

internal fun videoFormatSelector(format: VideoFormat): String? {
    val id = format.format_id?.takeIf { Regex("""^[A-Za-z0-9._-]+$""").matches(it) } ?: return null
    return if (format.hasAudio()) id else "$id+bestaudio/best"
}

internal fun isValidProxyUrl(proxy: String): Boolean {
    val uri =
        try {
            URI(proxy)
        } catch (_: Exception) {
            return false
        }
    return uri.scheme in setOf("http", "https", "socks4", "socks4a", "socks5") &&
        !uri.host.isNullOrBlank() && uri.userInfo == null
}

internal fun resolveYtDlpExecutable(
    configuredExecutable: String,
    resourcesDirectory: String? = System.getProperty("compose.application.resources.dir"),
): String {
    val configured = configuredExecutable.trim().ifBlank { "yt-dlp" }
    if (!configured.equals("yt-dlp", ignoreCase = true)) return configured
    val bundledExecutable = resourcesDirectory?.let { File(it, "yt-dlp.exe") }
    return if (bundledExecutable?.isFile == true) bundledExecutable.absolutePath else configured
}

internal fun bundledFfmpegLocationArguments(
    resourcesDirectory: String? = System.getProperty("compose.application.resources.dir"),
): List<String> {
    val ffmpegDirectory = resourcesDirectory?.let { File(it, "ffmpeg") } ?: return emptyList()
    return if (File(ffmpegDirectory, "ffmpeg.exe").isFile) {
        listOf("--ffmpeg-location", ffmpegDirectory.absolutePath)
    } else {
        emptyList()
    }
}

internal fun bundledDenoArguments(
    resourcesDirectory: String? = System.getProperty("compose.application.resources.dir"),
): List<String> {
    val denoExecutable = resourcesDirectory?.let { File(it, "deno.exe") } ?: return emptyList()
    return if (denoExecutable.isFile) {
        listOf("--js-runtimes", "deno:${denoExecutable.absolutePath}")
    } else {
        emptyList()
    }
}

internal fun estimateDownloadSizeBytes(
    video: VideoDetails,
    maxHeight: Int?,
    audioFormat: String?,
    audioQuality: String,
): Long? {
    if (audioFormat != null) {
        val targetBitrateKbps = Regex("""^(\d+)K$""").matchEntire(audioQuality)?.groupValues?.get(1)?.toLongOrNull()
        if (targetBitrateKbps != null && video.duration != null && video.duration.isFinite() && video.duration > 0) {
            return (video.duration * targetBitrateKbps * 1000 / 8).toLong()
        }
        return video.formats
            .filter { it.hasAudio() && !it.hasVideo() }
            .maxByOrNull { it.abr ?: it.estimatedSizeBytes()?.toDouble() ?: 0.0 }
            ?.estimatedSizeBytes()
    }

    val formats = video.formats
    val videoFormats = formats.filter { it.hasVideo() && (maxHeight == null || (it.height ?: 0) <= maxHeight) }
    val audioFormats = formats.filter { it.hasAudio() && !it.hasVideo() }
    val mp4Videos = videoFormats.filter { it.ext == "mp4" }
    val m4aAudios = audioFormats.filter { it.ext == "m4a" }

    fun combinedSize(videoFormat: VideoFormat, audioFormat: VideoFormat): Long? {
        val videoSize = videoFormat.estimatedSizeBytes() ?: return null
        val audioSize = audioFormat.estimatedSizeBytes() ?: return null
        return videoSize + audioSize
    }

    val preferredVideo = mp4Videos.maxByOrNull { it.height ?: 0 }
    val preferredAudio = m4aAudios.maxByOrNull { it.abr ?: it.estimatedSizeBytes()?.toDouble() ?: 0.0 }
    if (preferredVideo != null && preferredAudio != null) return combinedSize(preferredVideo, preferredAudio)

    val fallbackVideo = videoFormats.maxByOrNull { it.height ?: 0 }
    val fallbackAudio = audioFormats.maxByOrNull { it.abr ?: it.estimatedSizeBytes()?.toDouble() ?: 0.0 }
    if (fallbackVideo != null && fallbackAudio != null) return combinedSize(fallbackVideo, fallbackAudio)

    val muxedFormats =
        formats.filter { it.hasVideo() && it.hasAudio() && (maxHeight == null || (it.height ?: 0) <= maxHeight) }
    val mp4MuxedFormat = muxedFormats.filter { it.ext == "mp4" }.maxByOrNull { it.height ?: 0 }
    if (mp4MuxedFormat != null) return mp4MuxedFormat.estimatedSizeBytes()
    return muxedFormats.maxByOrNull { it.height ?: 0 }?.estimatedSizeBytes()
}

internal fun formatFileSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var size = bytes.toDouble()
    for (unit in units) {
        size /= 1024
        if (size < 1024 || unit == units.last()) {
            return "${"%.1f".format(java.util.Locale.ROOT, size)} $unit"
        }
    }
    return "$bytes B"
}

internal fun videoFormatSelector(maxHeight: Int?): String {
    val heightFilter = maxHeight?.let { "[height<=$it]" }.orEmpty()
    return "(bestvideo[ext=mp4]$heightFilter+bestaudio[ext=m4a])/" +
        "(bestvideo$heightFilter+bestaudio)/" +
        "best[ext=mp4]$heightFilter/best$heightFilter"
}

class DownloadControl {
    private val process = AtomicReference<Process?>()
    private val paused = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    val wasPaused: Boolean
        get() = paused.get()

    val wasCancelled: Boolean
        get() = cancelled.get()

    fun pause() {
        if (cancelled.get()) return
        paused.set(true)
        process.get()?.destroy()
    }

    fun cancel() {
        cancelled.set(true)
        paused.set(false)
        process.get()?.destroy()
    }

    internal fun attach(runningProcess: Process) {
        process.set(runningProcess)
        if (paused.get() || cancelled.get()) runningProcess.destroy()
    }

    internal fun detach(runningProcess: Process) {
        process.compareAndSet(runningProcess, null)
    }
}

class DownloadPausedException : Exception()

class DownloadCancelledException : Exception()

internal fun isValidHttpUrl(url: String): Boolean {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
    return uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
}

internal fun parseDroppedUrl(text: String?): String? =
    text?.lineSequence()
        ?.map(String::trim)
        ?.firstOrNull { line ->
            line.isNotEmpty() && !line.startsWith("#") && isValidHttpUrl(line)
        }

internal fun requireHttpUrl(url: String) {
    require(isValidHttpUrl(url)) {
        "Enter a valid HTTP or HTTPS URL. yt-dlp will determine whether the site is supported."
    }
}

internal fun userFriendlyYtDlpError(message: String): String =
    if (Regex("""unsupported url|no suitable extractor|not a valid url""", RegexOption.IGNORE_CASE)
            .containsMatchIn(message)
    ) {
        "This URL is invalid or this site is not supported by yt-dlp.\n$message"
    } else {
        message
    }
