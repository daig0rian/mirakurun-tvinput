package com.daig0rian.mirakurun.tvinput

import android.content.Context

internal object MirakurunPreferences {

    private const val PREFS_NAME = "mirakurun_settings"
    private const val KEY_URL = "mirakurun_url"
    private const val KEY_HIDE_INACTIVE_SUBCHANNELS = "hide_inactive_subchannels"
    private const val DEFAULT_URL = "http://192.168.0.0:40772"

    fun getUrl(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_URL, DEFAULT_URL) ?: DEFAULT_URL

    fun isUrlConfigured(context: Context): Boolean =
        getUrl(context) != DEFAULT_URL

    fun setUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URL, url.trimEnd('/'))
            .apply()
    }

    /**
     * マルチ編成でないサブチャンネルを隠すかどうか。デフォルトは無効
     * (従来通り全サービスを登録する)。有効にすると、マルチ編成の間だけ
     * サブチャンネルが登録される。
     */
    fun isHideInactiveSubchannels(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HIDE_INACTIVE_SUBCHANNELS, false)

    fun setHideInactiveSubchannels(context: Context, hide: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HIDE_INACTIVE_SUBCHANNELS, hide)
            .apply()
    }
}
