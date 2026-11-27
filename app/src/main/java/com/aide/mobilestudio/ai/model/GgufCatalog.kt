package com.aide.mobilestudio.ai.model

/**
 * Discovery shortcuts for the GGUF downloader.
 *
 * These are search queries, not hard-coded model URLs. Hugging Face still
 * returns the actual repositories and files, so a shortcut can never point at
 * a file that does not exist; an empty query means "popular GGUF" (the API
 * sorts by downloads).
 */
data class GgufSuggestion(
    val id: String,
    val labelEn: String,
    val query: String,
    val popular: Boolean = false,
)

object GgufCatalog {

    val suggestions: List<GgufSuggestion> = listOf(
        GgufSuggestion("popular", "Popular", "", popular = true),
        GgufSuggestion("qwen", "Qwen", "Qwen"),
        GgufSuggestion("llama", "Llama", "Llama"),
        GgufSuggestion("gemma", "Gemma", "Gemma"),
        GgufSuggestion("phi", "Phi", "Phi"),
        GgufSuggestion("mistral", "Mistral", "Mistral"),
        GgufSuggestion("deepseek", "DeepSeek", "DeepSeek"),
        GgufSuggestion("glm", "GLM", "GLM"),
        GgufSuggestion("kimi", "Kimi", "Kimi"),
        GgufSuggestion("minimax", "MiniMax", "MiniMax"),
        GgufSuggestion("yi", "Yi", "Yi"),
        GgufSuggestion("ernie", "ERNIE", "ERNIE"),
        GgufSuggestion("command-r", "Command R", "Command-R"),
        GgufSuggestion("code", "Code", "code"),
        GgufSuggestion("korean", "Korean", "korean"),
        GgufSuggestion("small", "Small", "3B"),
    )
}
