package com.aide.mobilestudio

import android.content.Context

/**
 * Build-log translator. English-only build: log lines are passed through
 * unchanged. (Previously translated Gradle build output into Korean; the
 * Korean translation tables were removed.)
 */
object BuildLogTranslator {
    fun translate(context: Context, line: String): String = line
}
