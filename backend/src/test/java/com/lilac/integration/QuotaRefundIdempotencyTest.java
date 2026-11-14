package com.lilac.integration;

import com.lilac.constant.UserConstant;
import com.lilac.domain.entity.Article;
import com.lilac.domain.entity.User;
import com.lilac.mapper.ArticleMapper;
import com.lilac.mapper.UserMapper;
import com.lilac.service.QuotaService;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配额退还幂等性集成测试（步骤 H1）。
 *
 * <p><b>为什么这个测试最重要</b>
 *
 * <p>步骤 C4 实现了「任务失败退还配额」，核心设计是<b>幂等</b>：
 * 失败回调可能因重试 / 多实例 / 重复触发而执行多次，
 * 如果无条件 {@code quota + 1}，用户会凭空多出配额 —— 这比"少退"更严重，
 * 因为它<b>可以被刷</b>。
 *
 * <p>但在此之前，这个设计<b>只有代码注释保证，没有任何测试验证</b>。
 * 注释说"CAS 抢占标志位能保证只退一次"，可如果 SQL 写错了呢？
 * 如果 MyBatis-Flex 的 {@code updateByQuery} 行为与预期不符呢？
 *
 * <p>本测试要回答的就是：<b>这个幂等性真的成立吗？</b>
 *
 * <p><b>为什么不用 {@code @Transactional}</b>
 *
 * <p>Spring 的 `@Transactional` 测试会在方法结束时回滚，看似省事。但：
 * <ul>
 *   <li>并发测试里，主线程的事务不会传播到子线程，
 *       子线程各自开新事务 —— 数据可见性与预期不符</li>
 *   <li>CAS 抢占依赖<b>真实提交</b>后的行锁行为，
 *       回滚模型下测不出真实竞争</li>
 * </ul>
 * 所以这里用「手动建数据 + finally 清理」的方式，保证测的是真实行为。
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("配额退还幂等性")
class QuotaRefundIdempotencyTest {

    @Autowired
    private QuotaService quotaService;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private ArticleMapper articleMapper;

    /** 每个测试创建的 taskId，用于事后清理 */
    private final List<String> createdTaskIds = new ArrayList<>();

    /** 每个测试创建的用户 id */
    private final List<Long> createdUserIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        // 先删文章（外键无约束，但保持逻辑顺序）
        for (String taskId : createdTaskIds) {
            articleMapper.deleteByQuery(QueryWrapper.create().where("taskId = ?", taskId));
        }
        for (Long userId : createdUserIds) {
            userMapper.deleteById(userId);
        }
        createdTaskIds.clear();
        createdUserIds.clear();
    }

    // region 测试数据构造

    private User createUser(String role, int quota) {
        User u = new User();
        u.setUserAccount("refund_test_" + UUID.randomUUID().toString().substring(0, 8));
        u.setUserPassword("pwd");
        u.setUserName("退款测试用户");
        u.setUserRole(role);
        u.setQuota(quota);
        u.setEditTime(LocalDateTime.now());
        u.setCreateTime(LocalDateTime.now());
        u.setUpdateTime(LocalDateTime.now());
        u.setIsDelete(0);
        userMapper.insert(u);
        assertNotNull(u.getId());
        createdUserIds.add(u.getId());
        return u;
    }

    private Article createArticle(Long userId, String taskId) {
        Article a = new Article();
        a.setTaskId(taskId);
        a.setUserId(userId);
        a.setTopic("测试选题");
        a.setStatus("FAILED");
        a.setPhase("CONTENT_GENERATING");
        a.setQuotaRefunded(0);
        a.setImageTotal(0);
        a.setImageFallbackCount(0);
        a.setImageDegraded(0);
        a.setCreateTime(LocalDateTime.now());
        a.setUpdateTime(LocalDateTime.now());
        a.setIsDelete(0);
        articleMapper.insert(a);
        createdTaskIds.add(taskId);
        return a;
    }

    private int quotaOf(Long userId) {
        return userMapper.selectOneById(userId).getQuota();
    }

    private Article articleOf(String taskId) {
        return articleMapper.selectOneByQuery(
                QueryWrapper.create().where("taskId = ?", taskId));
    }

    // endregion

    // region 核心幂等场景

    @Test
    @DisplayName("【核心】同一 taskId 调用 5 次，配额只增加 1")
    void repeatedCallsRefundOnlyOnce() {
        User user = createUser(UserConstant.DEFAULT_ROLE, 10);
        String taskId = "refund-task-" + UUID.randomUUID();
        createArticle(user.getId(), taskId);

        int before = quotaOf(user.getId());

        // 模拟失败回调被触发 5 次
        boolean first = quotaService.refundQuotaOnce(taskId);
        boolean second = quotaService.refundQuotaOnce(taskId);
        boolean third = quotaService.refundQuotaOnce(taskId);
        boolean fourth = quotaService.refundQuotaOnce(taskId);
        boolean fifth = quotaService.refundQuotaOnce(taskId);

        assertTrue(first, "第一次应真正退还");
        assertFalse(second, "第二次应被幂等拦截");
        assertFalse(third, "第三次应被幂等拦截");
        assertFalse(fourth, "第四次应被幂等拦截");
        assertFalse(fifth, "第五次应被幂等拦截");

        assertEquals(before + 1, quotaOf(user.getId()),
                "配额应只增加 1，实际增加了 " + (quotaOf(user.getId()) - before));
        assertEquals(1, articleOf(taskId).getQuotaRefunded(),
                "退还标志位应为 1");
    }

    @Test
    @DisplayName("不同 taskId 各自独立退还（互不干扰）")
    void differentTasksRefundIndependently() {
        User user = createUser(UserConstant.DEFAULT_ROLE, 10);
        String t1 = "refund-task-a-" + UUID.randomUUID();
        String t2 = "refund-task-b-" + UUID.randomUUID();
        createArticle(user.getId(), t1);
        createArticle(user.getId(), t2);

        int before = quotaOf(user.getId());

        assertTrue(quotaService.refundQuotaOnce(t1));
        assertTrue(quotaService.refundQuotaOnce(t2));

        assertEquals(before + 2, quotaOf(user.getId()),
                "两个不同任务应各退一次");
    }

    @Test
    @DisplayName("已标记 quotaRefunded=1 的任务不再退还")
    void alreadyMarkedNotRefunded() {
        User user = createUser(UserConstant.DEFAULT_ROLE, 10);
        String taskId = "refund-task-pre-" + UUID.randomUUID();
        Article a = createArticle(user.getId(), taskId);

        // 手动把标志位设为 1（模拟历史已退过的数据）
        Article patch = new Article();
        patch.setId(a.getId());
        patch.setQuotaRefunded(1);
        articleMapper.update(patch);

        int before = quotaOf(user.getId());
        boolean refunded = quotaService.refundQuotaOnce(taskId);

        assertFalse(refunded, "已标记的任务不应退还");
        assertEquals(before, quotaOf(user.getId()), "配额不应变化");
    }

    // endregion

    // region 边界与异常场景

    @Test
    @DisplayName("taskId 为空 / 不存在时安全返回 false，不抛异常")
    void invalidTaskIdSafe() {
        assertFalse(quotaService.refundQuotaOnce(null), "null 应返回 false");
        assertFalse(quotaService.refundQuotaOnce(""), "空串应返回 false");
        assertFalse(quotaService.refundQuotaOnce("   "), "空白串应返回 false");
        assertFalse(quotaService.refundQuotaOnce("nonexistent-" + UUID.randomUUID()),
                "不存在的任务应返回 false");
    }

    @Test
    @DisplayName("用户不存在时安全返回 false")
    void userNotExists() {
        // 构造一个 userId 指向不存在用户的文章
        String taskId = "refund-task-nouser-" + UUID.randomUUID();
        Article a = new Article();
        a.setTaskId(taskId);
        a.setUserId(999999999L);
        a.setTopic("孤儿任务");
        a.setStatus("FAILED");
        a.setQuotaRefunded(0);
        a.setImageTotal(0);
        a.setImageFallbackCount(0);
        a.setImageDegraded(0);
        a.setCreateTime(LocalDateTime.now());
        a.setUpdateTime(LocalDateTime.now());
        a.setIsDelete(0);
        articleMapper.insert(a);
        createdTaskIds.add(taskId);

        assertFalse(quotaService.refundQuotaOnce(taskId), "用户不存在应返回 false");
    }

    // endregion

    // region VIP / 管理员不退还

    @Nested
    @DisplayName("VIP 与管理员")
    class PrivilegedUsers {

        @Test
        @DisplayName("【关键】VIP 用户的任务失败时不增加配额")
        void vipNotRefunded() {
            User vip = createUser(UserConstant.VIP_ROLE, 10);
            String taskId = "refund-task-vip-" + UUID.randomUUID();
            createArticle(vip.getId(), taskId);

            int before = quotaOf(vip.getId());
            boolean refunded = quotaService.refundQuotaOnce(taskId);

            assertFalse(refunded, "VIP 创建任务时未扣配额，不应退还");
            assertEquals(before, quotaOf(vip.getId()),
                    "VIP 配额不应变化；若无此保护，VIP 可通过反复失败刷配额");
            assertEquals(1, articleOf(taskId).getQuotaRefunded(),
                    "仍应标记为已处理，避免反复判定");
        }

        @Test
        @DisplayName("管理员用户的任务失败时不增加配额")
        void adminNotRefunded() {
            User admin = createUser(UserConstant.ADMIN_ROLE, 10);
            String taskId = "refund-task-admin-" + UUID.randomUUID();
            createArticle(admin.getId(), taskId);

            int before = quotaOf(admin.getId());
            assertFalse(quotaService.refundQuotaOnce(taskId));
            assertEquals(before, quotaOf(admin.getId()));
        }

        @Test
        @DisplayName("VIP 反复调用也不会增加配额")
        void vipRepeatedCallsNoIncrease() {
            User vip = createUser(UserConstant.VIP_ROLE, 10);
            String taskId = "refund-task-vip2-" + UUID.randomUUID();
            createArticle(vip.getId(), taskId);

            int before = quotaOf(vip.getId());
            for (int i = 0; i < 5; i++) {
                quotaService.refundQuotaOnce(taskId);
            }
            assertEquals(before, quotaOf(vip.getId()), "5 次调用后 VIP 配额仍应不变");
        }
    }

    // endregion

    // region 并发

    @Test
    @DisplayName("【核心】20 线程并发调用同一 taskId，配额只增加 1")
    void concurrentRefundOnlyOnce() throws Exception {
        User user = createUser(UserConstant.DEFAULT_ROLE, 100);
        String taskId = "refund-task-conc-" + UUID.randomUUID();
        createArticle(user.getId(), taskId);

        int before = quotaOf(user.getId());
        int threads = 20;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(threads);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());

        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        startGate.await();
                        boolean r = quotaService.refundQuotaOnce(taskId);
                        if (r) {
                            successCount.incrementAndGet();
                        } else {
                            failCount.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    } finally {
                        doneGate.countDown();
                    }
                });
            }
            startGate.countDown();   // 同时放行，制造真实竞争
            assertTrue(doneGate.await(30, TimeUnit.SECONDS), "并发任务应在 30s 内完成");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(0, errors.size(), "并发调用不应抛异常，实际: " + errors);
        assertEquals(1, successCount.get(),
                "20 个线程中应只有 1 个真正退还成功，实际 " + successCount.get());
        assertEquals(threads - 1, failCount.get());
        assertEquals(before + 1, quotaOf(user.getId()),
                "配额应只 +1，实际 +" + (quotaOf(user.getId()) - before)
                        + "（若大于 1 说明 CAS 失效，用户可刷配额）");
    }

    // endregion
}
