package com.daig0rian.mirakurun.tvinput

import android.app.Activity
import android.content.Intent
import android.media.tv.TvContract
import android.media.tv.TvInputManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.util.Log
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ACTION_SETUP_INPUTS = "android.media.tv.action.SETUP_INPUTS"

class MainActivity : Activity() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var statusText: TextView
    private lateinit var watchButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.text_status)
        watchButton = findViewById(R.id.button_watch)
        val setupButton = findViewById<Button>(R.id.button_setup)

        val hideSubchannelsSwitch = findViewById<Switch>(R.id.switch_hide_subchannels)
        hideSubchannelsSwitch.isChecked =
            MirakurunPreferences.isHideInactiveSubchannels(this)
        hideSubchannelsSwitch.setOnCheckedChangeListener { _, isChecked ->
            MirakurunPreferences.setHideInactiveSubchannels(this, isChecked)
            if (isChecked) {
                SubchannelVisibilityWorker.schedule(this)
            }
            applySubchannelVisibility()
        }

        setupButton.setOnClickListener {
            val setupIntent = Intent(ACTION_SETUP_INPUTS)
            if (setupIntent.resolveActivity(packageManager) != null) {
                startActivity(setupIntent)
            } else {
                Toast.makeText(this, "Mirakurun TV Input を利用するには TV アプリが必要です", Toast.LENGTH_LONG).show()
                val storeIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.tv"))
                startActivity(storeIntent)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val channelCount = queryChannelCount()
        statusText.text = if (channelCount > 0) {
            "${channelCount} チャンネル登録済み"
        } else {
            "チャンネル未登録"
        }

        val tvIntent = Intent(Intent.ACTION_VIEW, TvContract.Channels.CONTENT_URI)
        if (channelCount > 0 && tvIntent.resolveActivity(packageManager) != null) {
            watchButton.visibility = View.VISIBLE
            watchButton.setOnClickListener { startActivity(tvIntent) }
        } else {
            watchButton.visibility = View.GONE
        }
    }

    /**
     * 設定変更を即時反映する。URL とチャンネルが登録済みなら再セットアップ
     * なしでサブチャンネルの登録状態を合わせ直す。
     */
    private fun applySubchannelVisibility() {
        val inputId = resolveInputId() ?: return
        if (!MirakurunPreferences.isUrlConfigured(this) || queryChannelCount() == 0) {
            Toast.makeText(
                this,
                "チャンネル設定でチャンネルを取得すると反映されます",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        statusText.text = "チャンネルリストを更新中..."
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val apiClient = MirakurunApiClient(
                        MirakurunPreferences.getUrl(this@MainActivity),
                    )
                    EpgSyncManager(this@MainActivity)
                        .syncSubchannelVisibility(inputId, apiClient)
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "サブチャンネル表示の反映に失敗: $e")
                Toast.makeText(
                    this@MainActivity,
                    "反映に失敗しました。チャンネル設定をやり直してください",
                    Toast.LENGTH_LONG,
                ).show()
            }
            onResume()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun queryChannelCount(): Int {
        val inputId = resolveInputId() ?: return 0
        val cursor = contentResolver.query(
            TvContract.buildChannelsUriForInput(inputId),
            arrayOf(TvContract.Channels._ID),
            null, null, null,
        )
        return cursor?.use { it.count } ?: 0
    }

    private fun resolveInputId(): String? {
        val manager = getSystemService(TvInputManager::class.java) ?: return null
        return manager.tvInputList
            .firstOrNull { it.serviceInfo.packageName == packageName }
            ?.id
    }
}
