package space.raychi.wellspring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import space.raychi.wellspring.api.ApiException;
import space.raychi.wellspring.dto.ArticleInput;
import space.raychi.wellspring.dto.VersionInput;
import space.raychi.wellspring.service.ArticleService;
import space.raychi.wellspring.service.InlinePostTags;
import space.raychi.wellspring.service.PublicFeedRateLimiter;

@ContextConfiguration(initializers = PostgresTestInitializer.class)
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:post_timeline;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "raychi.admin.username=test-admin",
        "raychi.assets.dir=./target/test-assets",
        "raychi.public-feed.max-requests-per-minute=100"
})
@AutoConfigureMockMvc
class PostTimelineAndInlineTagsTest {
    @DynamicPropertySource
    static void credentials(DynamicPropertyRegistry registry) {
        registry.add("raychi.admin.password-hash",
                () -> new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("test-password"));
    }

    @Autowired ArticleService contents;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;

    @Test
    void inlineTagExtractorSkipsHeadingsCodeAndLinksAndStripsTrailingPunctuation() {
        String md = """
                # Markdown 标题不是标签

                今天整理了笔记，[参考链接](https://example.com/page#anchor) 和 `inline #code` 不算。

                ```bash
                #fenced-code-tag
                echo #ignored
                ```

                最后加上标签 #随想，还有 #设计！以及 #ray-chi #随想。
                """;
        assertThat(InlinePostTags.extract(md)).containsExactly("随想", "设计", "ray-chi");
    }

    @Test
    void postSaveAndPublishSyncInlineTagsAndClearWhenRemoved() {
        var draft = contents.create("POST", new ArticleInput(null, null, "", "", "短帖 #随想 #设计", List.of("不应采用"), null, null));
        assertThat(draft.tags()).containsExactly("随想", "设计");

        var published = contents.publish(draft.id(), new VersionInput(draft.version()));
        assertThat(published.tags()).containsExactly("随想", "设计");

        var cleared = contents.save(published.id(), new ArticleInput(published.version(), null, "", "", "去掉标签后的正文", List.of("旧标签"), null, null));
        assertThat(cleared.tags()).isEmpty();
        String tooLongTag = "a".repeat(41);
        assertThatThrownBy(() -> contents.save(cleared.id(), new ArticleInput(cleared.version(), null, "", "", "超长标签 #" + tooLongTag, List.of(), null, null)))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        contents.delete(cleared.id(), new VersionInput(cleared.version()));
    }

    @Test
    void publicMonthsAndMonthFilteringRespectAsiaShanghaiBoundaries() throws Exception {
        // 2026-10-31T16:30:00Z == 2026-11-01 00:30 +08:00 (Shanghai Nov)
        Instant shanghaiNov = Instant.parse("2026-10-31T16:30:00Z");
        // 2026-10-31T15:30:00Z == 2026-10-31 23:30 +08:00 (Shanghai Oct)
        Instant shanghaiOct = Instant.parse("2026-10-31T15:30:00Z");
        Instant shanghaiSep = Instant.parse("2026-09-15T04:00:00Z");

        var pNov = publishPost("十一月帖子 #月度", shanghaiNov);
        var pOct = publishPost("十月帖子 #月度", shanghaiOct);
        var pSep = publishPost("九月帖子 #其他", shanghaiSep);
        var draftOnly = contents.create("POST", new ArticleInput(null, null, "", "", "草稿 #月度", List.of(), null, null));

        try {
            var monthsAll = contents.listPublicMonths("POST", null);
            assertThat(monthsAll).extracting(m -> m.month() + ":" + m.count())
                    .containsExactly("2026-11:1", "2026-10:1", "2026-09:1");

            var monthsTagged = contents.listPublicMonths("POST", "月度");
            assertThat(monthsTagged).extracting(m -> m.month() + ":" + m.count())
                    .containsExactly("2026-11:1", "2026-10:1");

            // until mode (default): from 2026-10 downwards includes Oct and Sep, excludes Nov
            var untilOct = contents.listPublic(1, 20, "POST", null, null, "latest", "2026-10", "until");
            assertThat(untilOct.items()).extracting(a -> a.id()).containsExactly(pOct, pSep);

            // exact mode: only Oct
            var exactOct = contents.listPublic(1, 20, "POST", null, null, "latest", "2026-10", "exact");
            assertThat(exactOct.items()).extracting(a -> a.id()).containsExactly(pOct);

            // HTTP endpoint checks & no session created
            var listRes = mvc.perform(get("/api/v1/public/contents").param("type", "POST").param("month", "2026-10"))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(listRes.getRequest().getSession(false)).isNull();

            var monthsRes = mvc.perform(get("/api/v1/public/contents/months").param("type", "POST").param("tag", "月度"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].month").value("2026-11"))
                    .andExpect(jsonPath("$[1].month").value("2026-10"))
                    .andReturn();
            assertThat(monthsRes.getRequest().getSession(false)).isNull();

            // Invalid month rejected with 400
            mvc.perform(get("/api/v1/public/contents").param("type", "POST").param("month", "2026-13"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
            mvc.perform(get("/api/v1/public/contents").param("type", "POST").param("month", "2026-10").param("monthMode", "bogus"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        } finally {
            for (String id : List.of(pNov, pOct, pSep, draftOnly.id())) {
                contents.delete(id, new VersionInput(contents.getAdmin(id).version()));
            }
        }
    }

    @Test
    void rateLimiterEnforcesPerMinuteWindowBoundedCapacityAndResetsNextMinute() {
        AtomicLong now = new AtomicLong(60_000L);
        PublicFeedRateLimiter limiter = new PublicFeedRateLimiter(2, 3, now::get);
        limiter.check("203.0.113.10");
        limiter.check("203.0.113.10");
        assertThatThrownBy(() -> limiter.check("203.0.113.10"))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(ex.code()).isEqualTo("PUBLIC_FEED_RATE_LIMITED");
                });
        // Bounded capacity: distinct IPs beyond maxTrackedKeys share the overflow bucket instead of growing unbounded.
        limiter.check("203.0.113.11");
        limiter.check("203.0.113.12");
        limiter.check("203.0.113.13");
        limiter.check("203.0.113.14");
        assertThatThrownBy(() -> limiter.check("203.0.113.15"))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        // Next minute resets the window
        now.addAndGet(60_000L);
        limiter.check("203.0.113.10");
    }

    private String publishPost(String body, Instant publishedAt) {
        var created = contents.create("POST", new ArticleInput(null, null, "", "", body, List.of(), null, null));
        contents.publish(created.id(), new VersionInput(created.version()));
        db.update("UPDATE articles SET published_at=? WHERE id=?", Timestamp.from(publishedAt), created.id());
        return created.id();
    }
}
