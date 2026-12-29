package app.com.tmlpocket.feature.launcher

import android.content.Context
import app.com.tmlpocket.feature.installation.domain.TranslationPack
import app.com.tmlpocket.feature.mods.LocalBatchEngine
import app.com.tmlpocket.feature.mods.TranslationScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ModTranslationWorker(
    @Suppress("UNUSED_PARAMETER") private val context: Context,
    private val pack: TranslationPack,
    @Suppress("UNUSED_PARAMETER") private val foreground: () -> Boolean,
) : LocalBatchEngine {
    private val calls = Mutex()

    override suspend fun process(
        texts: List<String>, scope: TranslationScope, preview: suspend (List<String>) -> Unit,
    ) = calls.withLock { execute(texts, scope, false, preview) }

    // Both lazy initialization paths run on the caller's file/IO dispatcher, not the UI thread.
    val pipeline by lazy { TranslationPipeline(pack, this) }

    suspend fun probe() = pipeline.probe { sample, scope ->
        calls.withLock { execute(listOf(sample), scope, true) {}.single() }
    }

    @Suppress("UNUSED_PARAMETER")
    private suspend fun execute(
        texts: List<String>, scope: TranslationScope, forceModel: Boolean, preview: suspend (List<String>) -> Unit,
    ): List<String> = throw TranslationFailure(
        "Built-in offline translation engine was removed in SunKing Lite. Install a translation plugin to enable offline translation.",
    )

    internal val isOpen get() = false

    fun close() {}
}
