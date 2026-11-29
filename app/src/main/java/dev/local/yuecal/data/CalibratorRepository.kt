package dev.local.yuecal.data

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.local.yuecal.di.IoDispatcher
import dev.local.yuecal.domain.AppSettings
import dev.local.yuecal.domain.AppReleaseInfo
import dev.local.yuecal.domain.CalibrationEntry
import dev.local.yuecal.domain.DashboardSummary
import dev.local.yuecal.domain.EntryProgress
import dev.local.yuecal.domain.ImportResult
import dev.local.yuecal.domain.JudgingEngine
import dev.local.yuecal.domain.ReviewTargetPlanner
import dev.local.yuecal.domain.SessionMode
import dev.local.yuecal.domain.Sm2Scheduler
import dev.local.yuecal.domain.StudyQuestion
import dev.local.yuecal.domain.StudyQuestionType
import dev.local.yuecal.domain.StudySession
import dev.local.yuecal.domain.SubmissionOutcome
import dev.local.yuecal.domain.statusLabel
import dev.local.yuecal.domain.todayEpochDay
import dev.local.yuecal.domain.todayStartEpochMillis
import dev.local.yuecal.domain.tomorrowStartEpochMillis
import dev.local.yuecal.media.AppAudioPlayer
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private data class ReviewCountsSnapshot(
    val dueEntries: Int,
    val dueWordEntries: Int,
    val dueExpressionEntries: Int,
    val incomingReviewEntries: Int,
    val newWordEntries: Int,
    val newExpressionEntries: Int,
    val startedEntries: Int,
    val startedWordEntries: Int,
    val startedExpressionEntries: Int,
)

private data class SessionTypeTargets(
    val wordLimit: Int,
    val expressionLimit: Int,
)

@Serializable
private data class GitHubReleasePayload(
    val tag_name: String,
    val html_url: String = GitHubSources.RELEASES_URL,
    val assets: List<GitHubReleaseAsset> = emptyList(),
)

@Serializable
private data class GitHubReleaseAsset(
    val name: String,
    val browser_download_url: String,
)

@Singleton
class CalibratorRepository @Inject constructor(
    private val database: AppDatabase,
    private val entryDao: EntryDao,
    private val progressDao: ProgressDao,
    private val sessionDao: SessionDao,
    private val settingsStore: AppSettingsStore,
    private val audioPlayer: AppAudioPlayer,
    @ApplicationContext private val context: Context,
    private val json: Json,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    val settings: Flow<AppSettings> = settingsStore.settings

    private val entryCounts = combine(
        entryDao.observeEntryCount(),
        entryDao.observeEntryCountByType("word"),
        entryDao.observeEntryCountByType("expression"),
    ) { totalEntries, wordEntries, expressionEntries ->
        Triple(totalEntries, wordEntries, expressionEntries)
    }

    private val reviewCounts = combine(
        progressDao.observeDueCount(todayEpochDay()),
        progressDao.observeDueCountByType("word", todayEpochDay()),
        progressDao.observeDueCountByType("expression", todayEpochDay()),
        progressDao.observeIncomingCount(todayEpochDay() + 1),
        progressDao.observeNewCountByType(
            startOfDayMillis = todayStartEpochMillis(),
            endOfDayMillis = tomorrowStartEpochMillis(),
            entryType = "word",
        ),
        progressDao.observeNewCountByType(
            startOfDayMillis = todayStartEpochMillis(),
            endOfDayMillis = tomorrowStartEpochMillis(),
            entryType = "expression",
        ),
        progressDao.observeStartedCount(),
        progressDao.observeStartedCountByType("word"),
        progressDao.observeStartedCountByType("expression"),
    ) { counts ->
        ReviewCountsSnapshot(
            dueEntries = counts[0] as Int,
            dueWordEntries = counts[1] as Int,
            dueExpressionEntries = counts[2] as Int,
            incomingReviewEntries = counts[3] as Int,
            newWordEntries = counts[4] as Int,
            newExpressionEntries = counts[5] as Int,
            startedEntries = counts[6] as Int,
            startedWordEntries = counts[7] as Int,
            startedExpressionEntries = counts[8] as Int,
        )
    }

    private val dashboardCounts = combine(
        entryCounts,
        reviewCounts,
        sessionDao.observeAttemptsCount(),
    ) { entries, review, attempts ->
        val reviewTargets = ReviewTargetPlanner.sessionTargets(
            wordDueEntries = review.dueWordEntries,
            wordStudiedEntries = review.startedWordEntries,
            expressionDueEntries = review.dueExpressionEntries,
            expressionStudiedEntries = review.startedExpressionEntries,
            hasDueReviewsToday = review.dueEntries > 0,
        )
        DashboardSummary(
            totalEntries = entries.first,
            wordEntries = entries.second,
            expressionEntries = entries.third,
            dueEntries = review.dueEntries,
            dueWordEntries = review.dueWordEntries,
            dueExpressionEntries = review.dueExpressionEntries,
            incomingReviewEntries = review.incomingReviewEntries,
            newWordEntries = review.newWordEntries,
            newExpressionEntries = review.newExpressionEntries,
            startedEntries = review.startedEntries,
            totalAttempts = attempts,
            dailyReviewGoal = reviewTargets.total,
        )
    }

    val dashboard: Flow<DashboardSummary> = combine(
        dashboardCounts,
        sessionDao.observeCorrectCount(),
        settingsStore.settings,
    ) { base, correct, settings ->
        base.copy(
            totalCorrect = correct ?: 0,
            dailyLearnGoal = settings.dailyLearnGoal,
        )
    }

    val libraryEntries: Flow<List<CalibrationEntry>> = entryDao.observeLibraryEntries().map { rows ->
        rows.map { it.toModel() }
    }

    val sentenceEntries: Flow<List<CalibrationEntry>> = libraryEntries.map { entries ->
        entries.filter { it.entryType == "sentence" }
    }

    fun observeNewEntriesStudied(
        entryType: String,
        startOfDayMillis: Long,
        endOfDayMillis: Long,
    ): Flow<Int> = progressDao.observeNewCountByType(
        startOfDayMillis = startOfDayMillis,
        endOfDayMillis = endOfDayMillis,
        entryType = entryType,
    )

    fun observeDueEntries(entryType: String, today: Long): Flow<Int> =
        progressDao.observeDueCountByType(entryType, today)

    fun searchEntries(query: String): Flow<List<CalibrationEntry>> {
        val trimmed = query.trim()
        return if (trimmed.isBlank()) {
            libraryEntries.map { it.take(80) }
        } else {
            entryDao.observeSearchResults(trimmed, 80).map { rows -> rows.map { it.toModel() } }
        }
    }

    suspend fun dueCountNow(): Int = withContext(ioDispatcher) {
        progressDao.dueCountNow(todayEpochDay())
    }

    private val seedLock = Mutex()
    private var checkedSeedVersion: String? = null

    suspend fun ensureBuiltinImported(force: Boolean = false): ImportResult = withContext(ioDispatcher) {
        seedLock.withLock { importBuiltinLocked(force) }
    }

    private fun readBundledContent(): ContentBundle =
        context.assets.open("builtin/content.json").bufferedReader().use { decodeBundle(it.readText()) }

    // Caller holds seedLock so first-launch seeding and GitHub refresh cannot interleave.
    private suspend fun importBuiltinLocked(
        force: Boolean,
        verifiedBundle: ContentBundle? = null,
    ): ImportResult {
        if (!force) checkedSeedVersion?.let { version ->
            return ImportResult(sourceLabel = "builtin", version = version, importedCount = 0)
        }
        val bundle = verifiedBundle ?: readBundledContent()
        val result = if (!force && settingsStore.snapshot().builtInSeedVersion == bundle.version) {
            ImportResult(sourceLabel = "builtin", version = bundle.version, importedCount = 0)
        } else {
            val imported = syncManagedBundle(bundle = bundle, defaultSource = "builtin")
            settingsStore.setBuiltInSeedVersion(bundle.version)
            imported
        }
        checkedSeedVersion = bundle.version
        return result
    }

    suspend fun importFromUri(uri: Uri): ImportResult = withContext(ioDispatcher) {
        val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: error("Unable to read import file.")
        val bundle = decodeBundle(text)
        val now = System.currentTimeMillis()
        val sourceLabel = "local-import"
        val entities = bundle.entries.map { asset ->
            asset.toEntity(
                createdAt = now,
                updatedAt = now,
                defaultSource = sourceLabel,
            )
        }
        entryDao.upsertEntries(entities)
        ImportResult(sourceLabel = sourceLabel, version = bundle.version, importedCount = entities.size)
    }

    suspend fun importFromGitHub(): ImportResult = withContext(ioDispatcher) {
        try {
            importFromGitHubPack()
        } catch (keep: RemotePackGuard.Rejected) {
            throw keep
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (packError: Exception) {
            throw IOException("GitHub 内容包暂不可用", packError)
        }
    }

    suspend fun fetchLatestAppRelease(): AppReleaseInfo = withContext(ioDispatcher) {
        val payload = json.decodeFromString(
            GitHubReleasePayload.serializer(),
            httpGetText(GitHubSources.LATEST_RELEASE_API_URL),
        )
        val latestVersion = payload.tag_name
            .removePrefix("jyut-soeng-v")
            .removePrefix("v")
            .ifBlank { payload.tag_name }
        val apkAsset = payload.assets.firstOrNull { asset ->
            asset.name.endsWith(".apk", ignoreCase = true)
        }
        AppReleaseInfo(
            version = latestVersion,
            tagName = payload.tag_name,
            releaseUrl = payload.html_url.ifBlank { GitHubSources.RELEASES_URL },
            apkDownloadUrl = apkAsset?.browser_download_url ?: GitHubSources.LATEST_APK_URL,
        )
    }

    suspend fun downloadAppRelease(release: AppReleaseInfo): File = withContext(ioDispatcher) {
        val updateRoot = File(context.cacheDir, "app-update")
        resetDirectory(updateRoot)
        val apkFile = File(updateRoot, "yuet-soeng-${release.version}.apk")
        downloadToFile(
            url = release.apkDownloadUrl,
            target = apkFile,
            accept = "application/vnd.android.package-archive",
        )
        apkFile
    }

    private suspend fun importFromGitHubPack(): ImportResult {
        val stage = File(context.cacheDir, "github-content-stage-${UUID.randomUUID()}")
        try {
            val extractedRoot = downloadGitHubPack(stage)
            // Require a real manifest here. The legacy local JSON-array path synthesizes a timestamp.
            val manifest = File(extractedRoot, "content.json").readText()
            val bundle = json.decodeFromString(ContentBundle.serializer(), manifest)
            return seedLock.withLock {
                val builtin = readBundledContent()
                RemotePackGuard.check(
                    builtin.generatedAt, builtin.entries, bundle.generatedAt, bundle.entries,
                    java.util.function.Function<ContentEntryAsset, String> { it.id },
                )

                // Validate/populate the new audio without replacing files the database references.
                val remoteAudio = prepareGitHubAudio(bundle, extractedRoot)
                val seedResult = importBuiltinLocked(force = false, verifiedBundle = builtin)
                if (bundle.entries == builtin.entries && remoteAudio.isEmpty()) {
                    return@withLock seedResult.copy(sourceLabel = "github", version = bundle.version)
                }
                syncManagedBundle(
                    bundle = bundle,
                    defaultSource = "github",
                    audioResolver = { asset -> asset.audioAsset?.let(remoteAudio::get) },
                )
            }
        } finally {
            stage.deleteRecursively()
        }
    }

    suspend fun buildSession(
        mode: SessionMode,
        entryType: String? = null,
    ): StudySession = withContext(ioDispatcher) {
        // First launch after an offline upgrade may race the background seed worker.
        if (entryType == "sentence") ensureBuiltinImported()
        val settings = settingsStore.snapshot()
        val today = todayEpochDay()
        val sentenceDailyProgress = if (entryType == "sentence" && mode == SessionMode.Learn) {
            progressDao.observeNewCountByType(
                startOfDayMillis = todayStartEpochMillis(),
                endOfDayMillis = tomorrowStartEpochMillis(),
                entryType = "sentence",
            ).first()
        } else {
            0
        }
        val targets = when (mode) {
            SessionMode.Learn -> buildLearningTargets(settings.dailyLearnGoal)
            SessionMode.Review -> buildReviewTargets(today)
        }
        val focusedLearnLimit = settings.dailyLearnGoal.coerceAtLeast(4)
        val wordLimit = when (entryType) {
            "word" -> if (mode == SessionMode.Learn) focusedLearnLimit else targets.wordLimit
            "expression" -> 0
            "sentence" -> 0
            else -> targets.wordLimit
        }
        val expressionLimit = when (entryType) {
            "word" -> 0
            "expression" -> if (mode == SessionMode.Learn) focusedLearnLimit else targets.expressionLimit
            "sentence" -> 0
            else -> targets.expressionLimit
        }
        val sentenceLimit = when {
            entryType != "sentence" -> 0
            mode == SessionMode.Learn ->
                (settings.dailySentenceLearnGoal - sentenceDailyProgress).coerceAtLeast(0)
            else -> {
                val dueSentenceCount = progressDao.dueCountNowByType("sentence", today)
                val studiedSentenceCount = progressDao.startedCountNowByType("sentence")
                ReviewTargetPlanner.sessionTarget(
                    dueEntries = dueSentenceCount,
                    studiedEntries = studiedSentenceCount,
                    hasDueReviewsToday = dueSentenceCount > 0,
                )
            }
        }
        val wordEntries = when (mode) {
            SessionMode.Learn -> selectLearningEntriesByType(
                entryType = "word",
                limit = wordLimit,
            )
            SessionMode.Review -> selectReviewEntriesByType(
                entryType = "word",
                today = today,
                limit = wordLimit,
            )
        }
        val expressionEntries = when (mode) {
            SessionMode.Learn -> selectLearningEntriesByType(
                entryType = "expression",
                limit = expressionLimit,
            )
            SessionMode.Review -> selectReviewEntriesByType(
                entryType = "expression",
                today = today,
                limit = expressionLimit,
            )
        }
        val sentenceEntries = when {
            sentenceLimit <= 0 -> emptyList()
            mode == SessionMode.Learn ->
                selectLearningEntriesByType(entryType = "sentence", limit = sentenceLimit)
            else -> selectReviewEntriesByType(entryType = "sentence", today = today, limit = sentenceLimit)
        }
        val chosenEntries = when (mode) {
            SessionMode.Learn -> interleaveEntries(
                first = wordEntries,
                second = expressionEntries,
            ) + sentenceEntries
            SessionMode.Review -> (wordEntries + expressionEntries + sentenceEntries).distinctBy { it.id }
        }
        // Room already ordered unseen sentences by editorial tier, and reviews by due date.
        // Reshuffling a mixed sentence session would let ordinary cards leapfrog the last
        // approved ones, or change the SRS order after an upgrade.
        val sessionEntries = if (entryType == "sentence") chosenEntries
            else chosenEntries.shuffled(Random(System.nanoTime()))
        val candidatePool = entryDao.getAllEntries()
        val questions = sessionEntries.map { entry ->
            val currentProgress = progressDao.getProgress(entry.id)?.toDomain()
            val options = if ((currentProgress?.repetitions ?: 0) >= 2) {
                buildMultipleChoiceOptions(
                    correctAnswer = entry.answerJyutping,
                    pool = candidatePool.filter { it.entryType == entry.entryType },
                )
            } else {
                emptyList()
            }
            StudyQuestion(
                entryId = entry.id,
                type = studyQuestionTypeFor(mode),
                displayText = entry.displayText,
                promptText = entry.promptText,
                answerJyutping = entry.answerJyutping,
                gloss = entry.gloss,
                options = options,
                audioAsset = entry.audioAsset,
                category = entry.category,
                notes = entry.notes,
                usageTip = entry.usageTip,
                exampleSentence = entry.exampleSentence,
                exampleTranslation = entry.exampleTranslation,
                sourceLabel = entry.sourceLabel,
                isProofreadStory = entry.entryType == "sentence" && entry.qualityPriority == 1,
            )
        }
        StudySession(
            sessionId = UUID.randomUUID().toString(),
            mode = mode,
            title = sessionTitle(mode = mode, entryType = entryType),
            questions = questions,
        )
    }

    private suspend fun selectLearningEntriesByType(
        entryType: String,
        limit: Int,
    ): List<CalibrationEntryEntity> {
        if (limit <= 0) return emptyList()
        return entryDao.getNewEntriesByType(entryType, limit)
    }

    private suspend fun selectReviewEntriesByType(
        entryType: String,
        today: Long,
        limit: Int,
    ): List<CalibrationEntryEntity> {
        if (limit <= 0) return emptyList()
        val dueEntries = entryDao.getDueEntriesByType(entryType, today, limit)
        if (dueEntries.size >= limit) return dueEntries

        val collected = dueEntries.toMutableList()
        val seenIds = collected.mapTo(mutableSetOf()) { it.id }

        entryDao.getScheduledEntriesByType(
            entryType = entryType,
            today = today,
            lookaheadDay = today + 1,
            limit = limit * 2,
        ).forEach { entry ->
            if (seenIds.add(entry.id) && collected.size < limit) {
                collected += entry
            }
        }
        if (collected.size >= limit) return collected

        entryDao.getStartedReviewEntriesByType(entryType, limit * 3).forEach { entry ->
            if (seenIds.add(entry.id) && collected.size < limit) {
                collected += entry
            }
        }
        return collected
    }

    private fun buildLearningTargets(goal: Int): SessionTypeTargets {
        val targetSize = goal.coerceAtLeast(4)
        val expressionLimit = (targetSize * 0.4f).roundToInt().coerceAtLeast(2)
        val wordLimit = (targetSize - expressionLimit).coerceAtLeast(2)
        return SessionTypeTargets(
            wordLimit = wordLimit,
            expressionLimit = expressionLimit,
        )
    }

    private suspend fun buildReviewTargets(today: Long): SessionTypeTargets {
        val wordDueCount = progressDao.dueCountNowByType("word", today)
        val wordStudiedCount = progressDao.startedCountNowByType("word")
        val expressionDueCount = progressDao.dueCountNowByType("expression", today)
        val expressionStudiedCount = progressDao.startedCountNowByType("expression")
        val hasDueReviewsToday = wordDueCount > 0 || expressionDueCount > 0
        val targets = ReviewTargetPlanner.sessionTargets(
            wordDueEntries = wordDueCount,
            wordStudiedEntries = wordStudiedCount,
            expressionDueEntries = expressionDueCount,
            expressionStudiedEntries = expressionStudiedCount,
            hasDueReviewsToday = hasDueReviewsToday,
        )
        return SessionTypeTargets(
            wordLimit = targets.wordLimit,
            expressionLimit = targets.expressionLimit,
        )
    }

    suspend fun submitAnswer(
        sessionId: String,
        question: StudyQuestion,
        selectedAnswer: String,
        responseMillis: Long,
    ): SubmissionOutcome = withContext(ioDispatcher) {
        val isCorrect = normalizeJyutpingAnswer(selectedAnswer) == normalizeJyutpingAnswer(question.answerJyutping)
        val quality = JudgingEngine.score(isCorrect, responseMillis, question.type)
        val currentProgress = progressDao.getProgress(question.entryId)?.toDomain()
        val nextProgress = Sm2Scheduler.next(currentProgress, quality)
        progressDao.upsertProgress(
            ReviewProgressEntity(
                entryId = question.entryId,
                repetitions = nextProgress.repetitions,
                intervalDays = nextProgress.intervalDays,
                easeFactor = nextProgress.easeFactor,
                nextReviewEpochDay = nextProgress.nextReviewEpochDay,
                lastReviewedAt = nextProgress.lastReviewedAt,
                totalCorrect = nextProgress.totalCorrect,
                totalAttempts = nextProgress.totalAttempts,
                streak = nextProgress.streak,
            ),
        )
        sessionDao.insertAttempt(
            StudyAttemptEntity(
                sessionId = sessionId,
                entryId = question.entryId,
                selectedAnswer = selectedAnswer,
                correctAnswer = question.answerJyutping,
                isCorrect = isCorrect,
                quality = quality,
                answeredAt = System.currentTimeMillis(),
                responseMillis = responseMillis,
            ),
        )
        SubmissionOutcome(
            isCorrect = isCorrect,
            correctAnswer = question.answerJyutping,
            updatedProgress = nextProgress,
            quality = quality,
        )
    }

    suspend fun playAudio(assetPath: String?) {
        withContext(Dispatchers.Main) {
            audioPlayer.playAsset(assetPath)
        }
    }

    suspend fun stopAudio() {
        withContext(Dispatchers.Main) {
            audioPlayer.stop()
        }
    }

    private suspend fun syncManagedBundle(
        bundle: ContentBundle,
        defaultSource: String,
        audioResolver: (ContentEntryAsset) -> String? = { null },
    ): ImportResult {
        val now = System.currentTimeMillis()
        val entities = bundle.entries.map { asset ->
            asset.toEntity(
                createdAt = now,
                updatedAt = now,
                defaultSource = defaultSource,
                audioOverride = audioResolver(asset),
            )
        }
        database.withTransaction {
            syncManagedEntries(
                incomingAssets = bundle.entries,
                incomingEntities = entities,
                updatedAt = now,
            )
        }
        return ImportResult(
            sourceLabel = defaultSource,
            version = bundle.version,
            importedCount = entities.size,
        )
    }

    private suspend fun syncManagedEntries(
        incomingAssets: List<ContentEntryAsset>,
        incomingEntities: List<CalibrationEntryEntity>,
        updatedAt: Long,
    ) {
        val existingEntries = entryDao.getAllEntriesIncludingArchived()
        val plan = ManagedEntrySyncPlanner.plan(
            existingEntries = existingEntries,
            incomingEntries = incomingAssets,
        )
        entryDao.upsertEntries(incomingEntities)

        val progressIds = (plan.aliasTargetByEntryId.keys + plan.aliasTargetByEntryId.values).distinct()
        val progressById = if (progressIds.isEmpty()) {
            emptyMap()
        } else {
            progressDao.getProgressByEntryIds(progressIds).associateBy { it.entryId }
        }

        plan.aliasTargetByEntryId.entries
            .groupBy(keySelector = { it.value }, valueTransform = { it.key })
            .forEach { (targetEntryId, sourceEntryIds) ->
                val uniqueSourceIds = sourceEntryIds.distinct()
                val progressRecords = buildList {
                    progressById[targetEntryId]?.let(::add)
                    uniqueSourceIds.forEach { sourceEntryId ->
                        progressById[sourceEntryId]?.let(::add)
                    }
                }
                val mergedProgress = ReviewProgressMerger.merge(
                    targetId = targetEntryId,
                    records = progressRecords,
                )
                if (mergedProgress != null) {
                    progressDao.upsertProgress(mergedProgress)
                }
                if (uniqueSourceIds.isNotEmpty()) {
                    progressDao.deleteProgressByEntryIds(uniqueSourceIds)
                    uniqueSourceIds.forEach { sourceEntryId ->
                        sessionDao.reassignAttempts(
                            sourceEntryId = sourceEntryId,
                            targetEntryId = targetEntryId,
                        )
                    }
                }
            }

        if (plan.archiveEntryIds.isNotEmpty()) {
            entryDao.archiveEntries(plan.archiveEntryIds.toList(), updatedAt = updatedAt)
        }
    }

    private fun downloadGitHubPack(stage: File): File {
        val zipFile = File(stage, "content.zip")
        val target = File(stage, "extracted")
        downloadToFile(
            url = GitHubSources.CONTENT_PACK_URL,
            target = zipFile,
            accept = "application/octet-stream",
        )
        unzip(zipFile = zipFile, targetDir = target)
        val manifests = target.walkTopDown().filter { it.isFile && it.name == "content.json" }.toList()
        return manifests.singleOrNull()?.parentFile
            ?: error("GitHub 内容包须包含唯一的 content.json")
    }

    private fun prepareGitHubAudio(bundle: ContentBundle, extractedRoot: File): Map<String, String> {
        val sourceRoot = extractedRoot.canonicalFile.toPath()
        val audioToCopy = bundle.entries.mapNotNull { it.audioAsset }.distinct().mapNotNull { relative ->
            require(relative.isNotBlank() && !File(relative).isAbsolute)
            val source = File(extractedRoot, relative).canonicalFile
            require(source.toPath().startsWith(sourceRoot) && source.toPath() != sourceRoot)
            if (packagedAssetExists(relative)) null else {
                require(source.isFile) { "GitHub 内容包缺少指定音频" }
                relative to source
            }
        }
        if (audioToCopy.isEmpty()) return emptyMap()
        val newRoot = File(context.filesDir, "github-content-packs/${UUID.randomUUID()}")
        try {
            return audioToCopy.associate { (relative, source) ->
                // This canonical relative path cannot escape the new immutable pack directory.
                val target = File(newRoot, sourceRoot.relativize(source.toPath()).toString())
                source.copyTo(target, overwrite = false)
                relative to target.absolutePath
            }
        } catch (failure: Exception) {
            // The DB cannot reference this new directory yet.
            newRoot.deleteRecursively()
            throw failure
        }
    }

    private fun decodeBundle(text: String): ContentBundle {
        return try {
            json.decodeFromString(ContentBundle.serializer(), text)
        } catch (_: SerializationException) {
            val entries = json.decodeFromString(ListSerializer(ContentEntryAsset.serializer()), text)
            ContentBundle(
                version = "import-${System.currentTimeMillis()}",
                generatedAt = Instant.now().toString(),
                entries = entries,
            )
        }
    }

    private fun ContentEntryAsset.toEntity(
        createdAt: Long,
        updatedAt: Long,
        defaultSource: String,
        audioOverride: String? = null,
    ): CalibrationEntryEntity = CalibrationEntryEntity(
        id = id,
        displayText = displayText,
        promptText = promptText,
        answerJyutping = answerJyutping,
        gloss = gloss,
        notes = notes,
        usageTip = usageTip,
        exampleSentence = exampleSentence,
        exampleTranslation = exampleTranslation,
        entryType = entryType.ifBlank { "word" },
        category = category,
        groupId = groupId.ifBlank { answerJyutping.dropLast(1) },
        tone = if (tone == 0) answerJyutping.lastOrNull()?.digitToIntOrNull() ?: 0 else tone,
        audioAsset = audioOverride ?: audioAsset,
        sourceLabel = sourceLabel.ifBlank { defaultSource },
        sortOrder = sortOrder.coerceAtLeast(1),
        qualityPriority = qualityPriority.coerceIn(0, 1),
        createdAt = createdAt,
        updatedAt = updatedAt,
        isActive = true,
    )

    private fun EntryWithProgress.toModel(): CalibrationEntry {
        val today = todayEpochDay()
        val progressModel = progress?.toDomain()
        return CalibrationEntry(
            id = entry.id,
            displayText = entry.displayText,
            promptText = entry.promptText,
            answerJyutping = entry.answerJyutping,
            gloss = entry.gloss,
            notes = entry.notes,
            usageTip = entry.usageTip,
            exampleSentence = entry.exampleSentence,
            exampleTranslation = entry.exampleTranslation,
            entryType = entry.entryType,
            category = entry.category,
            groupId = entry.groupId,
            tone = entry.tone,
            audioAsset = entry.audioAsset,
            sourceLabel = entry.sourceLabel,
            statusLabel = progressModel.statusLabel(today),
        )
    }

    private fun ReviewProgressEntity.toDomain(): EntryProgress = EntryProgress(
        repetitions = repetitions,
        intervalDays = intervalDays,
        easeFactor = easeFactor,
        nextReviewEpochDay = nextReviewEpochDay,
        lastReviewedAt = lastReviewedAt,
        totalCorrect = totalCorrect,
        totalAttempts = totalAttempts,
        streak = streak,
    )

    private fun httpGetText(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "CantoCalibrator/0.1.0")
        }
        return connection.inputStream.bufferedReader().use { it.readText() }
    }

    private fun downloadToFile(
        url: String,
        target: File,
        accept: String,
    ) {
        target.parentFile?.mkdirs()
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            requestMethod = "GET"
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", "CantoCalibrator/0.1.0")
        }
        if (connection.responseCode !in 200..299) {
            throw IOException("HTTP ${connection.responseCode} while fetching $url")
        }
        connection.inputStream.use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
            }
        }
    }

    private fun unzip(
        zipFile: File,
        targetDir: File,
    ) {
        ZipInputStream(zipFile.inputStream().buffered()).use { zipInput ->
            var entry = zipInput.nextEntry
            val targetRootPath = targetDir.canonicalFile.toPath()
            while (entry != null) {
                val outputFile = File(targetDir, entry.name)
                val outputPath = outputFile.canonicalFile.toPath()
                require(outputPath.startsWith(targetRootPath)) { "GitHub 内容包路径非法" }
                if (entry.isDirectory) {
                    outputFile.mkdirs()
                } else {
                    outputFile.parentFile?.mkdirs()
                    outputFile.outputStream().use { output ->
                        zipInput.copyTo(output)
                    }
                }
                zipInput.closeEntry()
                entry = zipInput.nextEntry
            }
        }
    }

    private fun resetDirectory(directory: File) {
        if (directory.exists()) {
            directory.deleteRecursively()
        }
        directory.mkdirs()
    }

    private fun packagedAssetExists(path: String): Boolean = runCatching {
        context.assets.open(path).use { }
        true
    }.getOrDefault(false)

    private fun interleaveEntries(
        first: List<CalibrationEntryEntity>,
        second: List<CalibrationEntryEntity>,
    ): List<CalibrationEntryEntity> {
        val result = mutableListOf<CalibrationEntryEntity>()
        val seenIds = mutableSetOf<String>()
        val maxSize = maxOf(first.size, second.size)
        for (index in 0 until maxSize) {
            listOfNotNull(first.getOrNull(index), second.getOrNull(index)).forEach { entry ->
                if (seenIds.add(entry.id)) {
                    result += entry
                }
            }
        }
        return result
    }

    private fun normalizeJyutpingAnswer(value: String): String = value
        .trim()
        .lowercase()
        .replace("·", " ")
        .replace("-", " ")
        .replace(Regex("[1-6]"), "")
        .replace(Regex("\\s+"), "")

    private fun buildMultipleChoiceOptions(
        correctAnswer: String,
        pool: List<CalibrationEntryEntity>,
    ): List<String> {
        val distractors = pool
            .asSequence()
            .map { it.answerJyutping }
            .filter { normalizeJyutpingAnswer(it) != normalizeJyutpingAnswer(correctAnswer) }
            .distinct()
            .shuffled()
            .take(3)
            .toList()
        return (distractors + correctAnswer).distinct().shuffled()
    }
}

internal fun studyQuestionTypeFor(mode: SessionMode): StudyQuestionType = when (mode) {
    SessionMode.Learn, SessionMode.Review -> StudyQuestionType.FillJyutping
}

internal fun sessionTitle(mode: SessionMode, entryType: String?): String = when (entryType) {
    "word" -> if (mode == SessionMode.Learn) "正音词学习" else "正音词复习"
    "expression" -> if (mode == SessionMode.Learn) "表达练习" else "表达复习"
    "sentence" -> if (mode == SessionMode.Learn) "句子学习" else "句子复习"
    else -> if (mode == SessionMode.Learn) "今日学习" else "今日复习"
}
