package com.data.profile.web.dao;

import com.data.profile.web.model.AgentTaskState;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * AI 助手写操作任务状态 Mapper（计划级审批 + 确定性执行 + 幂等）。
 *
 * @author SmartSi
 */
@Mapper
public interface AgentTaskStateMapper {

    /** 落库一条待审批计划（status=pending）。 */
    int insert(AgentTaskState state);

    /** 按计划ID查询（审批往返定位）。 */
    AgentTaskState selectByPlanId(@Param("planId") String planId);

    /**
     * 查询同幂等键 + 同用户、已执行成功的历史计划（重试/重复审批去重用），按 id 倒序。
     */
    List<AgentTaskState> selectExecutedByIdempotencyKey(@Param("idempotencyKey") String idempotencyKey,
                                                        @Param("userId") String userId);

    /**
     * 状态机 CAS 流转：仅当当前状态等于 {@code from} 时才更新为 {@code to}，返回受影响行数。
     * 用于并发防护（双击审批/重复请求只允许一次成功流转）。
     */
    int compareAndSetStatus(@Param("planId") String planId,
                            @Param("from") String from,
                            @Param("to") String to);

    /** 写入终态与执行结果JSON。 */
    int updateResult(@Param("planId") String planId,
                     @Param("status") String status,
                     @Param("result") String result);

    /**
     * 在线指标：按状态聚合指定时间之后的任务态条数。
     * 返回每个元素为 {@code {status=..., cnt=...}}（用于审批拒绝率/执行成功率）。
     *
     * @param since 起始时间（含）；为空则不限时间
     */
    List<Map<String, Object>> statByStatus(@Param("since") Date since);

    /**
     * 守卫：统计某用户、某意图、指定时间之后已成功执行（executed）的写操作次数（配额限流用）。
     */
    int countExecuted(@Param("userId") String userId,
                      @Param("intent") String intent,
                      @Param("since") Date since);
}
