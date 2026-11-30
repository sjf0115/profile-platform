package com.data.profile.web.dao;

import com.data.profile.web.model.AgentTrace;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * AI 助手结构化审计轨迹 Mapper。
 */
@Mapper
public interface AgentTraceMapper {

    int insert(AgentTrace trace);

    /**
     * 按会话查询轨迹（按 id 升序，用于审计回放）
     */
    List<AgentTrace> selectBySessionId(@Param("sessionId") String sessionId);

    /**
     * 按阶段查询最近 limit 条轨迹（shadow 分类人工抽检用）
     */
    List<AgentTrace> selectRecentByPhase(@Param("phase") String phase, @Param("limit") int limit);

    /**
     * 在线指标：按意图聚合指定阶段、指定时间之后的轨迹条数。
     * 返回每个元素为 {@code {intent=..., cnt=...}}（用于意图分布与 fallback 率）。
     *
     * @param phase 阶段（live/shadow/slot/plan/approve）；为空则不限阶段
     * @param since 起始时间（含）；为空则不限时间
     */
    List<Map<String, Object>> statIntentByPhase(@Param("phase") String phase, @Param("since") Date since);

    /**
     * 在线指标：按状态聚合指定阶段、指定时间之后的轨迹条数。
     * 返回每个元素为 {@code {status=..., cnt=...}}（用于澄清率/错误率）。
     *
     * @param phase 阶段；为空则不限阶段
     * @param since 起始时间（含）；为空则不限时间
     */
    List<Map<String, Object>> statStatusByPhase(@Param("phase") String phase, @Param("since") Date since);
}
