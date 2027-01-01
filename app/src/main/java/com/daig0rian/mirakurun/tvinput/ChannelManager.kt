package com.daig0rian.mirakurun.tvinput

import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.tv.TvContract
import android.net.Uri
import android.util.Log

class ChannelManager(private val context: Context) {

    fun syncChannels(
        inputId: String,
        services: List<MirakurunService>,
        apiClient: MirakurunApiClient? = null,
    ): Int {
        // serviceType == 1 (デジタルTV) のみ対象。ラジオ(2)・データ放送(0xA0等)は除外。
        val tvServices = services.filter { it.serviceType == 1 }
        val serviceKeys = tvServices.map { Pair(it.networkId, it.serviceId) }.toSet()

        if (!MirakurunPreferences.isHideInactiveSubchannels(context)) {
            // デフォルト: 従来通り全サービスを登録する
            return registerChannels(inputId, tvServices, apiClient)
        }
        // サブチャンネルはここでは登録しない。Sony 等の OEM は
        // COLUMN_BROWSABLE へのアクセスをサードパーティに許可しないため、
        // マルチ編成の間だけ EpgSyncManager が登録する。
        val mains = tvServices.filter {
            !Subchannels.isSubchannel(it.networkId, it.serviceId, serviceKeys)
        }
        return registerChannels(inputId, mains, apiClient)
    }

    /**
     * 既存チャンネルを全削除し、渡された順序で登録し直す。
     *
     * チャンネルリストの並びは登録順になるため、マルチ編成中の
     * サブチャンネルを主サービスの直後に置くには、追加登録ではなく
     * サービス順での全件再登録が必要。
     *
     * 削除と再登録は applyBatch で原子的に行う。1 件ずつ削除・登録すると
     * Sony の TV アプリが「チャンネルが消えた」と判断して入力の
     * チャンネルリスト/並び順データを破棄し、再セットアップするまで
     * チャンネルが表示されなくなる (2027-01-01 に KJ-50X80J で確認)。
     * ロゴ取得はバッチ前に済ませ、バッチ中はネットワークを待たない。
     */
    fun registerChannels(
        inputId: String,
        services: List<MirakurunService>,
        apiClient: MirakurunApiClient? = null,
    ): Int {
        val logos = if (apiClient != null) {
            services.mapNotNull { service ->
                apiClient.fetchLogo(service.id)?.let { service.id to it }
            }.toMap()
        } else {
            emptyMap()
        }

        val operations = ArrayList<ContentProviderOperation>(services.size + 1)
        operations += ContentProviderOperation
            .newDelete(TvContract.buildChannelsUriForInput(inputId))
            .build()
        for (service in services) {
            operations += ContentProviderOperation
                .newInsert(TvContract.Channels.CONTENT_URI)
                .withValues(channelValues(inputId, service))
                .build()
        }
        val results = context.contentResolver.applyBatch(TvContract.AUTHORITY, operations)

        var count = 0
        // results[0] は削除件数、以降が登録順のチャンネル URI
        for ((index, service) in services.withIndex()) {
            val channelUri = results.getOrNull(index + 1)?.uri ?: continue
            count++
            logos[service.id]?.let { storeChannelLogo(channelUri, service.id, it) }
        }
        return count
    }

    /**
     * 差分だけを登録/削除する。主サービスには触らない。
     *
     * 全件削除+再登録 (applyBatch でも) は Sony の TV アプリに
     * 「入力のチャンネルが消えた」と判断され、チャンネルリスト/並び順
     * データが破棄される (2027-01-01 18:06 KJ-50X80J で再確認:
     * applyBatch 化後も delete data from provider が発生し、
     * 利用できるチャンネルはありません になった)。
     * 追加したサブチャンネルはリスト末尾に並ぶが、消えるよりまし。
     */
    fun applyChannelDiff(
        inputId: String,
        toInsert: List<MirakurunService>,
        toDeleteChannelIds: List<Long>,
        apiClient: MirakurunApiClient? = null,
    ) {
        if (toInsert.isEmpty() && toDeleteChannelIds.isEmpty()) return
        val logos = if (apiClient != null) {
            toInsert.mapNotNull { service ->
                apiClient.fetchLogo(service.id)?.let { service.id to it }
            }.toMap()
        } else {
            emptyMap()
        }
        val operations = ArrayList<ContentProviderOperation>()
        for (channelId in toDeleteChannelIds) {
            operations += ContentProviderOperation
                .newDelete(TvContract.buildChannelUri(channelId))
                .build()
        }
        for (service in toInsert) {
            operations += ContentProviderOperation
                .newInsert(TvContract.Channels.CONTENT_URI)
                .withValues(channelValues(inputId, service))
                .build()
        }
        val results = context.contentResolver.applyBatch(TvContract.AUTHORITY, operations)
        for ((index, service) in toInsert.withIndex()) {
            val channelUri = results.getOrNull(toDeleteChannelIds.size + index)?.uri ?: continue
            logos[service.id]?.let { storeChannelLogo(channelUri, service.id, it) }
        }
    }

    private fun channelValues(inputId: String, service: MirakurunService): ContentValues =
        ContentValues().apply {
            put(TvContract.Channels.COLUMN_INPUT_ID, inputId)
            put(TvContract.Channels.COLUMN_DISPLAY_NAME, service.name)
            put(TvContract.Channels.COLUMN_DISPLAY_NUMBER, service.displayNumber())
            put(TvContract.Channels.COLUMN_SERVICE_ID, service.serviceId)
            put(TvContract.Channels.COLUMN_ORIGINAL_NETWORK_ID, service.networkId)
            put(TvContract.Channels.COLUMN_TYPE, service.channelType.toTifChannelType())
            put(TvContract.Channels.COLUMN_SERVICE_TYPE, TvContract.Channels.SERVICE_TYPE_AUDIO_VIDEO)
            put(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID, service.id.toString())
        }

    private fun storeChannelLogo(channelUri: Uri, serviceId: Long, bitmap: Bitmap) {
        val logoUri = TvContract.buildChannelLogoUri(channelUri)
        try {
            context.contentResolver.openOutputStream(logoUri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        } catch (e: Exception) {
            Log.w(TAG, "ロゴ保存失敗 (serviceId=$serviceId): $e")
        }
    }

    private fun String.toTifChannelType(): String = when (this) {
        "GR" -> TvContract.Channels.TYPE_DVB_T
        "BS" -> TvContract.Channels.TYPE_DVB_S
        "CS" -> TvContract.Channels.TYPE_DVB_S2
        else -> TvContract.Channels.TYPE_OTHER
    }

    companion object {
        private const val TAG = "ChannelManager"
    }
}

/**
 * サブチャンネル判定。
 *
 * 地上波は局ごとに networkId が異なり、サブチャンネルは主サービスの
 * serviceId + 1, +2, ... と連番になる。BS/CS は複数の局が同じ networkId を
 * 共有するが、局ごとの主サービスは離れた serviceId を持ち、サブチャンネルだけが
 * 主サービスの直後に連番で並ぶ (例: BS日テレ 141/142/143)。
 * そのため「同じ networkId で serviceId - 1 のサービスが存在する」ものを
 * サブチャンネルとし、連番の先頭を主サービスとする。
 */
object Subchannels {

    fun isSubchannel(networkId: Int, serviceId: Int, serviceKeys: Set<Pair<Int, Int>>): Boolean =
        Pair(networkId, serviceId - 1) in serviceKeys

    /** サブチャンネルの主サービスの serviceId。主サービス自身ならそのまま返す。 */
    fun mainServiceId(networkId: Int, serviceId: Int, serviceKeys: Set<Pair<Int, Int>>): Int {
        var main = serviceId
        while (Pair(networkId, main - 1) in serviceKeys) {
            main--
        }
        return main
    }
}
