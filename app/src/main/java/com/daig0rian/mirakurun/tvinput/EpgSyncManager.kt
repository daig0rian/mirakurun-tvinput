package com.daig0rian.mirakurun.tvinput

import android.content.ContentValues
import android.content.Context
import android.media.tv.TvContract
import android.util.Log

class EpgSyncManager(private val context: Context) {

    fun syncEpg(
        inputId: String,
        apiClient: MirakurunApiClient,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ) {
        val channelMap = buildChannelMap(inputId)
        if (channelMap.isEmpty()) {
            Log.w(TAG, "登録済みチャンネルが見つかりません。チャンネル登録を先に行ってください。")
            return
        }

        Log.i(TAG, "番組情報を取得中...")
        val allPrograms = apiClient.fetchPrograms()
        Log.i(TAG, "番組数: ${allPrograms.size}")

        // (serviceId, networkId) でグループ化
        val programsByService = allPrograms.groupBy { Pair(it.serviceId, it.networkId) }

        // マルチ編成中のサブチャンネルだけを登録し、それ以外は削除する
        reconcileSubchannels(inputId, apiClient, channelMap, programsByService)
        val updatedChannelMap = buildChannelMap(inputId)

        val total = updatedChannelMap.size
        updatedChannelMap.entries.forEachIndexed { index, (key, channelId) ->
            onProgress(index + 1, total)
            val programs = programsByService[key] ?: emptyList()
            if (programs.isNotEmpty()) {
                upsertPrograms(channelId, programs)
            }
        }

        Log.i(TAG, "EPG 同期完了")
    }

    /**
     * サブチャンネルの表示状態だけを軽量に同期する (15 分間隔ワーカー用)。
     * 番組表の再登録は行わず、マルチ編成の集合が変わったときだけ
     * チャンネルを再登録する。
     */
    fun syncSubchannelVisibility(inputId: String, apiClient: MirakurunApiClient) {
        val channelMap = buildChannelMap(inputId)
        if (channelMap.isEmpty()) return
        val programsByService = apiClient.fetchPrograms()
            .groupBy { Pair(it.serviceId, it.networkId) }
        reconcileSubchannels(inputId, apiClient, channelMap, programsByService)
    }

    /**
     * サブチャンネルの登録状態をマルチ編成に合わせる。
     *
     * Sony 等の OEM は COLUMN_BROWSABLE へのアクセスをサードパーティに
     * 許可しない (SecurityException) ため、表示/非表示の切り替えではなく
     * チャンネル自体の登録/削除で隠す。マルチ編成で主サービスと異なる
     * 番組を放送している間だけ登録し、それ以外は削除する。
     */
    private fun reconcileSubchannels(
        inputId: String,
        apiClient: MirakurunApiClient,
        channelMap: Map<Pair<Int, Int>, Long>,
        programsByService: Map<Pair<Int, Int>, List<MirakurunProgram>>,
    ) {
        val tvServices = apiClient.fetchServices().filter { it.serviceType == 1 }
        val serviceKeys = tvServices.map { Pair(it.networkId, it.serviceId) }.toSet()
        val now = System.currentTimeMillis()

        fun currentTitle(serviceId: Int, networkId: Int): String? =
            programsByService[Pair(serviceId, networkId)]
                ?.firstOrNull { it.startAtMillis <= now && now < it.startAtMillis + it.durationMillis }
                ?.name

        val hideInactive = MirakurunPreferences.isHideInactiveSubchannels(context)
        val activeSubs = tvServices.filter { service ->
            if (!Subchannels.isSubchannel(service.networkId, service.serviceId, serviceKeys)) {
                return@filter false
            }
            if (!hideInactive) {
                // オプション無効時は全サブチャンネルを登録する
                // (有効→無効に切り替えた場合の復元もここで行う)
                return@filter true
            }
            val mainServiceId = Subchannels.mainServiceId(service.networkId, service.serviceId, serviceKeys)
            val subTitle = currentTitle(service.serviceId, service.networkId)
            subTitle != null && subTitle != currentTitle(mainServiceId, service.networkId)
        }
        // channelMap のキーは (serviceId, networkId)
        val registeredSubs = tvServices.filter { service ->
            Subchannels.isSubchannel(service.networkId, service.serviceId, serviceKeys) &&
                channelMap.containsKey(Pair(service.serviceId, service.networkId))
        }

        if (activeSubs.map { Pair(it.networkId, it.serviceId) }.toSet() ==
            registeredSubs.map { Pair(it.networkId, it.serviceId) }.toSet()
        ) {
            return
        }

        // 追加登録だとサブチャンネルがリスト末尾に並んでしまうため、
        // 主サービスとマルチ編成中のサブチャンネルをサービス順で全件再登録する。
        // チャンネル ID は変わるが、並びが保たれる。
        Log.i(TAG, "マルチ編成の変化により全チャンネル再登録 (サブ ${activeSubs.size} 件)")
        val activeKeys = activeSubs.map { Pair(it.networkId, it.serviceId) }.toSet()
        val toRegister = tvServices.filter { service ->
            !Subchannels.isSubchannel(service.networkId, service.serviceId, serviceKeys) ||
                Pair(service.networkId, service.serviceId) in activeKeys
        }
        ChannelManager(context).registerChannels(inputId, toRegister, apiClient)
    }

    private fun buildChannelMap(inputId: String): Map<Pair<Int, Int>, Long> {
        val map = mutableMapOf<Pair<Int, Int>, Long>()
        val cursor = context.contentResolver.query(
            TvContract.buildChannelsUriForInput(inputId),
            arrayOf(
                TvContract.Channels._ID,
                TvContract.Channels.COLUMN_SERVICE_ID,
                TvContract.Channels.COLUMN_ORIGINAL_NETWORK_ID,
            ),
            null, null, null,
        ) ?: return map

        cursor.use {
            val idIdx = it.getColumnIndexOrThrow(TvContract.Channels._ID)
            val sidIdx = it.getColumnIndexOrThrow(TvContract.Channels.COLUMN_SERVICE_ID)
            val nidIdx = it.getColumnIndexOrThrow(TvContract.Channels.COLUMN_ORIGINAL_NETWORK_ID)
            while (it.moveToNext()) {
                map[Pair(it.getInt(sidIdx), it.getInt(nidIdx))] = it.getLong(idIdx)
            }
        }
        return map
    }

    private fun upsertPrograms(channelId: Long, programs: List<MirakurunProgram>) {
        context.contentResolver.delete(
            TvContract.buildProgramsUriForChannel(channelId),
            null, null,
        )

        val values = programs.map { program ->
            ContentValues().apply {
                put(TvContract.Programs.COLUMN_CHANNEL_ID, channelId)
                put(TvContract.Programs.COLUMN_TITLE, program.name)
                put(TvContract.Programs.COLUMN_START_TIME_UTC_MILLIS, program.startAtMillis)
                put(TvContract.Programs.COLUMN_END_TIME_UTC_MILLIS, program.startAtMillis + program.durationMillis)
                program.description?.let { put(TvContract.Programs.COLUMN_SHORT_DESCRIPTION, it) }
            }
        }.toTypedArray()

        if (values.isNotEmpty()) {
            context.contentResolver.bulkInsert(TvContract.Programs.CONTENT_URI, values)
        }
    }

    companion object {
        private const val TAG = "EpgSyncManager"
    }
}
