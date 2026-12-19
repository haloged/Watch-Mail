package com.wm.wearmail.data.repo

import com.wm.wearmail.model.Draft
import kotlinx.coroutines.flow.Flow

/**
 * 草稿仓储。
 *
 * 离线暂存语义：发送失败或用户在无网络时保存，草稿写入本地库，
 * 待网络恢复后由 [com.wm.wearmail.sync.SyncService.flushPendingDrafts] 自动投递。
 * `lastError` 只记录最近一次失败原因，**不影响**草稿参与自动补投。
 */
interface DraftRepository {

    /** 观察全部草稿（按创建时间倒序） */
    fun observeDrafts(): Flow<List<Draft>>

    /** 观察待投递草稿（全部未发出的草稿；lastError 仅是失败原因记录） */
    fun observePending(): Flow<List<Draft>>

    /** 新增或更新草稿，返回草稿 id */
    suspend fun save(draft: Draft): Long

    /** 读取单条草稿 */
    suspend fun draft(id: Long): Draft?

    /** 查找同一封内容（账户/收件人/主题/正文一致）的已有草稿，用于失败落草稿去重 */
    suspend fun findMatchingUnsent(accountId: Long, to: String, subject: String, body: String): Draft?

    /** 删除草稿（发送成功后调用） */
    suspend fun delete(id: Long)

    /** 记录发送失败原因（不影响草稿继续参与自动补投） */
    suspend fun markError(id: Long, error: String?)

    /** 待投递草稿列表（同步引擎使用，非 Flow） */
    suspend fun pending(): List<Draft>

    suspend fun deleteByAccount(accountId: Long)
}
