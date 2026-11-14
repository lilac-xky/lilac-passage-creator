package com.lilac.mapper;

import com.lilac.domain.entity.User;
import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 用户 Mapper
 *
 * <p>⚠️ <b>表名必须加反引号</b>：{@code user} 是 SQL 标准保留字。
 *
 * <p>这不是风格问题 —— 步骤 H1 的集成测试在 H2 上跑这条 SQL 时直接报
 * {@code Syntax error: UPDATE [*]user ... expected "identifier"}。
 * MySQL 之所以"看起来能用"，是因为它对未加引号的保留字有一定的容错，
 * 但这是<b>依赖实现巧合</b>：换数据库、开启某些严格模式、
 * 或未来升版本都可能直接报错。
 *
 * <p>加上反引号后，SQL 在 MySQL 与 H2（MySQL 兼容模式）下都能正确解析。
 */
@Mapper
public interface UserMapper extends BaseMapper<User> {

    /**
     * 原子扣减 1 次配额。
     *
     * <p>用 {@code WHERE quota > 0} 做原子校验，通过影响行数判断是否成功，
     * 避免"先查后改"的并发丢失更新。
     */
    @Update("UPDATE `user` SET `quota` = `quota` - 1 WHERE `id` = #{userId} AND `quota` > 0")
    int decrementQuota(@Param("userId") Long userId);

    /**
     * 退还 1 次配额（步骤 C4）。
     *
     * <p>用于任务在执行阶段失败时把创建任务时扣掉的配额还回去。
     *
     * <p><b>幂等性说明</b>：本方法本身不幂等，多次调用会多次退还。
     * 幂等由调用方保证 —— {@code QuotaService.refundQuotaOnce}
     * 通过先 CAS 抢占 {@code article.quotaRefunded} 标志位再调用本方法，
     * 确保同一任务只会退还一次。该行为由
     * {@code QuotaRefundIdempotencyTest} 验证（含 20 线程并发场景）。
     */
    @Update("UPDATE `user` SET `quota` = `quota` + 1 WHERE `id` = #{userId}")
    int incrementQuota(@Param("userId") Long userId);
}
