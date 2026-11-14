package com.lilac.integration;

import com.lilac.domain.dto.article.ArticleState;
import com.lilac.domain.entity.Article;
import com.lilac.domain.entity.User;
import com.lilac.enums.ArticlePhaseEnum;
import com.lilac.enums.ArticleStatusEnum;
import com.lilac.mapper.ArticleMapper;
import com.lilac.mapper.UserMapper;
import com.lilac.service.ArticleService;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.AfterEach;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文章状态机与配图降级统计的集成测试（步骤 I1）。
 *
 * <p><b>覆盖什么</b>
 * <ul>
 *   <li>{@code updateArticleStatus}：状态流转与错误信息写入</li>
 *   <li>{@code updatePhase}：阶段推进</li>
 *   <li>{@code saveArticleContent}：降级统计的核心逻辑（E1/E2）</li>
 * </ul>
 *
 * <p><b>为什么这些值得测</b>
 *
 * <p>降级统计是 E2 的基础 —— 它决定了用户能不能看到「本文有 N 张配图是占位图」。
 * 如果 {@code imageDegraded} 算错了：
 * <ul>
 *   <li>算漏 → 用户看到一片虚假的"已完成"，正是 E1 发现的原始问题</li>
 *   <li>算多 → 每篇文章都报降级，提示失去意义</li>
 * </ul>
 *
 * <p>而 30% 阈值、大小写不敏感、边界情况（0 张图 / 全部降级）
 * 这些细节，纯逻辑单测（`ArticleVOImageDegradedTest`）只能测 VO 转换，
 * **测不到真正落库的结果**。
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("文章状态机与降级统计")
class ArticleStateMachineTest {

    @Autowired
    private ArticleService articleService;

    @Autowired
    private ArticleMapper articleMapper;

    @Autowired
    private UserMapper userMapper;

    private final List<String> createdTaskIds = new ArrayList<>();
    private final List<Long> createdUserIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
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

    private User createUser() {
        User u = new User();
        u.setUserAccount("state_test_" + UUID.randomUUID().toString().substring(0, 8));
        u.setUserPassword("pwd");
        u.setUserRole("user");
        u.setQuota(10);
        u.setEditTime(LocalDateTime.now());
        u.setCreateTime(LocalDateTime.now());
        u.setUpdateTime(LocalDateTime.now());
        u.setIsDelete(0);
        userMapper.insert(u);
        createdUserIds.add(u.getId());
        return u;
    }

    private String createTask(Long userId) {
        String taskId = "state-task-" + UUID.randomUUID();
        Article a = new Article();
        a.setTaskId(taskId);
        a.setUserId(userId);
        a.setTopic("状态机测试");
        a.setStatus(ArticleStatusEnum.PENDING.getValue());
        a.setPhase(ArticlePhaseEnum.PENDING.getValue());
        a.setQuotaRefunded(0);
        a.setImageTotal(0);
        a.setImageFallbackCount(0);
        a.setImageDegraded(0);
        a.setCreateTime(LocalDateTime.now());
        a.setUpdateTime(LocalDateTime.now());
        a.setIsDelete(0);
        articleMapper.insert(a);
        createdTaskIds.add(taskId);
        return taskId;
    }

    private Article load(String taskId) {
        return articleMapper.selectOneByQuery(QueryWrapper.create().where("taskId = ?", taskId));
    }

    /** 构造一个含指定数量配图的 ArticleState；fallbackCount 张标为 PICSUM */
    private ArticleState buildState(String taskId, int totalImages, int fallbackCount, String fallbackCase) {
        ArticleState state = new ArticleState();
        state.setTaskId(taskId);

        ArticleState.TitleResult title = new ArticleState.TitleResult();
        title.setMainTitle("主标题");
        title.setSubTitle("副标题");
        state.setTitle(title);

        ArticleState.OutlineResult outline = new ArticleState.OutlineResult();
        List<ArticleState.OutlineSection> sections = new ArrayList<>();
        ArticleState.OutlineSection sec = new ArticleState.OutlineSection();
        sec.setSection(1);
        sec.setTitle("章节一");
        sec.setPoints(List.of("要点"));
        sections.add(sec);
        outline.setSections(sections);
        state.setOutline(outline);

        state.setContent("正文内容");
        state.setFullContent("含图全文");

        List<ArticleState.ImageResult> images = new ArrayList<>();
        for (int i = 0; i < totalImages; i++) {
            ArticleState.ImageResult img = new ArticleState.ImageResult();
            img.setPosition(i + 1);
            img.setUrl("https://cdn.example.com/" + i + ".png");
            if (i < fallbackCount) {
                // 前 fallbackCount 张设为降级
                img.setMethod(fallbackCase);
            } else {
                img.setMethod("PEXELS");
            }
            images.add(img);
        }
        state.setImages(images);
        return state;
    }

    // endregion

    // region 状态机

    @Nested
    @DisplayName("状态与阶段流转")
    class StatusAndPhase {

        @Test
        @DisplayName("updateArticleStatus 写入中文状态值")
        void updateStatusWritesChineseValue() {
            User u = createUser();
            String taskId = createTask(u.getId());

            articleService.updateArticleStatus(taskId, ArticleStatusEnum.PROCESSING, null);
            Article a = load(taskId);
            assertEquals("处理中", a.getStatus(), "status 应存中文枚举值，不是 name()");
        }

        @Test
        @DisplayName("updateArticleStatus 记录错误信息")
        void updateStatusRecordsError() {
            User u = createUser();
            String taskId = createTask(u.getId());

            articleService.updateArticleStatus(taskId, ArticleStatusEnum.FAILED, "LLM 调用超时");
            Article a = load(taskId);
            assertEquals("失败", a.getStatus());
            assertEquals("LLM 调用超时", a.getErrorMessage());
        }

        @Test
        @DisplayName("updateArticleStatus 传入 null 错误信息会覆盖旧值")
        void nullErrorClearsPrevious() {
            User u = createUser();
            String taskId = createTask(u.getId());

            articleService.updateArticleStatus(taskId, ArticleStatusEnum.FAILED, "先失败");
            assertEquals("先失败", load(taskId).getErrorMessage());

            articleService.updateArticleStatus(taskId, ArticleStatusEnum.COMPLETED, null);
            Article a = load(taskId);
            assertEquals("已完成", a.getStatus());
            assertNull(a.getErrorMessage(), "成功后应清空错误信息");
        }

        @Test
        @DisplayName("updatePhase 推进阶段，不影响 status")
        void updatePhaseKeepsStatus() {
            User u = createUser();
            String taskId = createTask(u.getId());
            articleService.updateArticleStatus(taskId, ArticleStatusEnum.PROCESSING, null);

            articleService.updatePhase(taskId, ArticlePhaseEnum.TITLE_GENERATING);
            Article a = load(taskId);
            assertEquals("TITLE_GENERATING", a.getPhase());
            assertEquals("处理中", a.getStatus(), "阶段变化不应影响 status");
        }

        @Test
        @DisplayName("完整三阶段流转：TITLE → OUTLINE → CONTENT")
        void fullPhaseProgression() {
            User u = createUser();
            String taskId = createTask(u.getId());
            articleService.updateArticleStatus(taskId, ArticleStatusEnum.PROCESSING, null);

            articleService.updatePhase(taskId, ArticlePhaseEnum.TITLE_GENERATING);
            assertEquals("TITLE_GENERATING", load(taskId).getPhase());

            articleService.updatePhase(taskId, ArticlePhaseEnum.TITLE_SELECTING);
            assertEquals("TITLE_SELECTING", load(taskId).getPhase());

            articleService.updatePhase(taskId, ArticlePhaseEnum.OUTLINE_GENERATING);
            articleService.updatePhase(taskId, ArticlePhaseEnum.OUTLINE_EDITING);
            assertEquals("OUTLINE_EDITING", load(taskId).getPhase());

            articleService.updatePhase(taskId, ArticlePhaseEnum.CONTENT_GENERATING);
            assertEquals("CONTENT_GENERATING", load(taskId).getPhase());
        }

        @Test
        @DisplayName("任务不存在时安全返回，不抛异常")
        void updateNonExistentTask() {
            // 不应抛异常
            articleService.updateArticleStatus("no-such-task", ArticleStatusEnum.FAILED, "x");
            articleService.updatePhase("no-such-task", ArticlePhaseEnum.TITLE_GENERATING);
        }
    }

    // endregion

    // region 降级统计（E1/E2 核心）

    @Nested
    @DisplayName("配图降级统计")
    class DegradationStats {

        @Test
        @DisplayName("无降级：imageFallbackCount=0，imageDegraded=0")
        void noFallback() {
            User u = createUser();
            String taskId = createTask(u.getId());

            articleService.saveArticleContent(taskId, buildState(taskId, 5, 0, "PICSUM"));
            Article a = load(taskId);

            assertEquals(5, a.getImageTotal());
            assertEquals(0, a.getImageFallbackCount());
            assertEquals(0, a.getImageDegraded());
            assertNotNull(a.getCompletedTime(), "保存内容应设置完成时间");
        }

        @Test
        @DisplayName("轻微降级（20% < 30% 阈值）：fallback=2，degraded=0")
        void minorFallback() {
            User u = createUser();
            String taskId = createTask(u.getId());

            articleService.saveArticleContent(taskId, buildState(taskId, 10, 2, "PICSUM"));
            Article a = load(taskId);

            assertEquals(10, a.getImageTotal());
            assertEquals(2, a.getImageFallbackCount());
            assertEquals(0, a.getImageDegraded(), "20% 未达 30% 阈值，不算严重降级");
        }

        @Test
        @DisplayName("【真实案例】10 张降级 5 张 = 50%：degraded=1")
        void severeCaseFromProduction() {
            User u = createUser();
            String taskId = createTask(u.getId());

            // 这就是实库里 368efa8a 那篇文章的数据形态
            articleService.saveArticleContent(taskId, buildState(taskId, 10, 5, "PICSUM"));
            Article a = load(taskId);

            assertEquals(10, a.getImageTotal());
            assertEquals(5, a.getImageFallbackCount());
            assertEquals(1, a.getImageDegraded(), "50% 超过阈值，必须标记为严重降级");
        }

        @Test
        @DisplayName("阈值边界：恰好 30% 应判为严重（>= 而非 >）")
        void exactlyThreshold() {
            User u = createUser();
            String taskId = createTask(u.getId());

            // 10 张降级 3 张 = 30%，恰好等于阈值
            articleService.saveArticleContent(taskId, buildState(taskId, 10, 3, "PICSUM"));
            Article a = load(taskId);

            assertEquals(3, a.getImageFallbackCount());
            assertEquals(1, a.getImageDegraded(),
                    "30% 应判严重（代码是 >= 30）；若改成 > 会漏掉边界");
        }

        @Test
        @DisplayName("阈值边界：29% 不应判为严重")
        void justBelowThreshold() {
            User u = createUser();
            String taskId = createTask(u.getId());

            // 100 张降级 29 张 = 29%
            articleService.saveArticleContent(taskId, buildState(taskId, 100, 29, "PICSUM"));
            Article a = load(taskId);

            assertEquals(29, a.getImageFallbackCount());
            assertEquals(0, a.getImageDegraded(), "29% 未达阈值");
        }

        @Test
        @DisplayName("【关键】大小写不敏感：Picsum / PICSUM / picsum 都算降级")
        void caseInsensitiveFallback() {
            User u = createUser();

            for (String variant : new String[]{"PICSUM", "Picsum", "picsum", "PiCsUm"}) {
                String taskId = createTask(u.getId());
                articleService.saveArticleContent(taskId, buildState(taskId, 4, 2, variant));
                Article a = load(taskId);
                assertEquals(2, a.getImageFallbackCount(),
                        "变体 " + variant + " 应被识别为降级（历史数据同时有两种写法）");
            }
        }

        @Test
        @DisplayName("全部降级：100%")
        void allFallback() {
            User u = createUser();
            String taskId = createTask(u.getId());

            articleService.saveArticleContent(taskId, buildState(taskId, 3, 3, "PICSUM"));
            Article a = load(taskId);

            assertEquals(3, a.getImageTotal());
            assertEquals(3, a.getImageFallbackCount());
            assertEquals(1, a.getImageDegraded());
        }

        @Test
        @DisplayName("零配图：不除零，degraded=0")
        void zeroImages() {
            User u = createUser();
            String taskId = createTask(u.getId());

            articleService.saveArticleContent(taskId, buildState(taskId, 0, 0, "PICSUM"));
            Article a = load(taskId);

            assertEquals(0, a.getImageTotal());
            assertEquals(0, a.getImageFallbackCount());
            assertEquals(0, a.getImageDegraded(), "0 张图时降级率算 0，不能除以 0");
        }

        @Test
        @DisplayName("images 为 null 时安全处理")
        void nullImages() {
            User u = createUser();
            String taskId = createTask(u.getId());

            ArticleState state = buildState(taskId, 0, 0, "PICSUM");
            state.setImages(null);

            articleService.saveArticleContent(taskId, state);
            Article a = load(taskId);

            assertEquals(0, a.getImageTotal());
            assertEquals(0, a.getImageFallbackCount());
            assertEquals(0, a.getImageDegraded());
            assertEquals("主标题", a.getMainTitle(), "其它字段仍应正常保存");
        }

        @Test
        @DisplayName("封面图从 position=1 的配图提取")
        void coverImageExtracted() {
            User u = createUser();
            String taskId = createTask(u.getId());

            ArticleState state = buildState(taskId, 3, 0, "PICSUM");
            // buildState 里 position 从 1 开始，url 形如 /0.png
            articleService.saveArticleContent(taskId, state);
            Article a = load(taskId);

            assertEquals("https://cdn.example.com/0.png", a.getCoverImage(),
                    "应按 position=1（数组第 0 个）取封面");
        }

        @Test
        @DisplayName("重复保存：降级统计会重新计算，不是累加")
        void repeatedSaveRecalculates() {
            User u = createUser();
            String taskId = createTask(u.getId());

            // 第一次：10 张降 5 张
            articleService.saveArticleContent(taskId, buildState(taskId, 10, 5, "PICSUM"));
            assertEquals(5, load(taskId).getImageFallbackCount());

            // 第二次：10 张全好
            articleService.saveArticleContent(taskId, buildState(taskId, 10, 0, "PICSUM"));
            Article a = load(taskId);
            assertEquals(0, a.getImageFallbackCount(), "重新保存应覆盖，不是累加");
            assertEquals(0, a.getImageDegraded(), "降级标记也应重置");
        }
    }

    // endregion

    // region 降级与配图方式组合

    @Test
    @DisplayName("混合图源：只有 PICSUM 计入降级，MERMAID/ICONIFY 不算")
    void mixedMethodsOnlyFallbackCounted() {
        User u = createUser();
        String taskId = createTask(u.getId());

        ArticleState state = new ArticleState();
        state.setTaskId(taskId);
        ArticleState.TitleResult t = new ArticleState.TitleResult();
        t.setMainTitle("T");
        t.setSubTitle("S");
        state.setTitle(t);
        ArticleState.OutlineResult o = new ArticleState.OutlineResult();
        o.setSections(List.of());
        state.setOutline(o);
        state.setContent("c");
        state.setFullContent("f");

        List<ArticleState.ImageResult> images = new ArrayList<>();
        String[] methods = {"PEXELS", "ICONIFY", "MERMAID", "PICSUM", "SVG_DIAGRAM"};
        for (int i = 0; i < methods.length; i++) {
            ArticleState.ImageResult img = new ArticleState.ImageResult();
            img.setPosition(i + 1);
            img.setUrl("https://cdn.example.com/m" + i + ".png");
            img.setMethod(methods[i]);
            images.add(img);
        }
        state.setImages(images);

        articleService.saveArticleContent(taskId, state);
        Article a = load(taskId);

        assertEquals(5, a.getImageTotal());
        assertEquals(1, a.getImageFallbackCount(), "5 张里只有 1 张 PICSUM，其余图源不算降级");
        assertEquals(0, a.getImageDegraded(), "1/5 = 20%，未达阈值");
    }

    // endregion
}
