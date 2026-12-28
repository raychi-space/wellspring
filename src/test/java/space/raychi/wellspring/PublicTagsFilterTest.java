package space.raychi.wellspring;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import space.raychi.wellspring.dto.ArticleInput;
import space.raychi.wellspring.dto.NameDto;
import space.raychi.wellspring.dto.VersionInput;
import space.raychi.wellspring.service.ArticleService;
import space.raychi.wellspring.service.ContentTrashService;
import space.raychi.wellspring.service.TaxonomyService;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:public_tags_filter;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa",
    "spring.datasource.password=",
    "raychi.admin.username=tags-admin"
})
@AutoConfigureMockMvc
class PublicTagsFilterTest {
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("raychi.admin.password-hash", () -> new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("isolated-test-password"));
    }
    @Autowired MockMvc mvc;
    @Autowired TaxonomyService taxonomy;
    @Autowired ArticleService contents;
    @Autowired ContentTrashService trash;

    @Test
    void filtersPublishedTagsByContentTypeWhilePreservingLegacyCatalogDefault() throws Exception {
        taxonomy.createTag(new NameDto("unused-tag"));
        taxonomy.createTag(new NameDto("draft-post-tag"));
        taxonomy.createTag(new NameDto("draft-article-tag"));

        // Draft post (not published)
        contents.create("POST", new ArticleInput(null, null, "", "", "Draft post #draft-post-tag", List.of(), null, null));

        // Published post
        var postDraft = contents.create("POST", new ArticleInput(null, null, "", "", "Live post #post-only #shared-tag", List.of(), null, null));
        contents.publish(postDraft.id(), new VersionInput(postDraft.version(), null, true));

        // Unpublished post
        var unpubPostDraft = contents.create("POST", new ArticleInput(null, null, "", "", "Unpub post #unpub-post-tag", List.of(), null, null));
        var unpubPost = contents.publish(unpubPostDraft.id(), new VersionInput(unpubPostDraft.version(), null, true));
        contents.unpublish(unpubPost.id(), new VersionInput(unpubPost.version()));

        // Trashed post
        var trashedPostDraft = contents.create("POST", new ArticleInput(null, null, "", "", "Trashed post #trashed-post-tag", List.of(), null, null));
        var trashedPost = contents.publish(trashedPostDraft.id(), new VersionInput(trashedPostDraft.version(), null, true));
        trash.trash(trashedPost.id(), new VersionInput(trashedPost.version()));

        // Draft article (not published)
        var draftArticle = contents.create("ARTICLE", null);
        contents.save(draftArticle.id(), new ArticleInput(draftArticle.version(), draftArticle.slug(), "Draft Article", "", "# Draft Article\n\nBody", List.of("draft-article-tag"), null, "未分类"));

        // Published article
        var pubArticleDraft = contents.create("ARTICLE", null);
        var pubArticleSaved = contents.save(pubArticleDraft.id(), new ArticleInput(pubArticleDraft.version(), pubArticleDraft.slug(), "Pub Article", "", "# Pub Article\n\nBody", List.of("article-only", "shared-tag"), null, "未分类"));
        contents.publish(pubArticleSaved.id(), new VersionInput(pubArticleSaved.version(), null, true));

        // Published article that will later be unpublished
        var tempArticleDraft = contents.create("ARTICLE", null);
        var tempArticleSaved = contents.save(tempArticleDraft.id(), new ArticleInput(tempArticleDraft.version(), tempArticleDraft.slug(), "Temp Article", "", "# Temp Article\n\nBody", List.of("temp-article-tag"), null, "未分类"));
        var tempArticlePub = contents.publish(tempArticleSaved.id(), new VersionInput(tempArticleSaved.version(), null, true));

        // Published article that will later be trashed
        var trashArticleDraft = contents.create("ARTICLE", null);
        var trashArticleSaved = contents.save(trashArticleDraft.id(), new ArticleInput(trashArticleDraft.version(), trashArticleDraft.slug(), "Trash Article", "", "# Trash Article\n\nBody", List.of("trash-article-tag"), null, "未分类"));
        var trashArticlePub = contents.publish(trashArticleSaved.id(), new VersionInput(trashArticleSaved.version(), null, true));

        // Legacy behavior: omitted type returns all catalog tags (including unused & draft-created catalog tags)
        mvc.perform(get("/api/v1/public/tags"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].name", hasItems(
                "unused-tag", "draft-post-tag", "draft-article-tag",
                "post-only", "shared-tag", "unpub-post-tag", "trashed-post-tag",
                "article-only", "temp-article-tag", "trash-article-tag")));

        // type=POST returns only tags attached to PUBLISHED posts
        mvc.perform(get("/api/v1/public/tags").param("type", "POST"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].name", contains("post-only", "shared-tag")));

        // type=THOUGHT matches type=POST
        mvc.perform(get("/api/v1/public/tags").param("type", "THOUGHT"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].name", contains("post-only", "shared-tag")));

        // type=ARTICLE returns only tags attached to PUBLISHED articles
        mvc.perform(get("/api/v1/public/tags").param("type", "ARTICLE"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].name", contains("article-only", "shared-tag", "temp-article-tag", "trash-article-tag")));

        // Unpublishing and trashing articles immediately excludes their tags from type=ARTICLE
        contents.unpublish(tempArticlePub.id(), new VersionInput(tempArticlePub.version()));
        trash.trash(trashArticlePub.id(), new VersionInput(trashArticlePub.version()));

        mvc.perform(get("/api/v1/public/tags").param("type", "ARTICLE"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].name", contains("article-only", "shared-tag")));

        // Blank or invalid type returns 400 VALIDATION_FAILED
        mvc.perform(get("/api/v1/public/tags").param("type", ""))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mvc.perform(get("/api/v1/public/tags").param("type", "INVALID"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void filtersPublishedCategoriesByContentTypeAndMonthsByCategory() throws Exception {
        taxonomy.createCategory(new NameDto("empty-cat"));
        taxonomy.createCategory(new NameDto("draft-cat"));
        taxonomy.createCategory(new NameDto("live-cat"));
        taxonomy.createCategory(new NameDto("unpub-cat"));
        taxonomy.createCategory(new NameDto("trashed-cat"));
        taxonomy.createCategory(new NameDto("months-cat-a"));
        taxonomy.createCategory(new NameDto("months-cat-b"));

        // Draft article (not published)
        var draftArticle = contents.create("ARTICLE", null);
        contents.save(draftArticle.id(), new ArticleInput(draftArticle.version(), draftArticle.slug(), "Draft Cat Article", "", "# Draft Cat Article\n\nBody", List.of(), null, "draft-cat"));

        // Published article in live-cat
        var liveDraft = contents.create("ARTICLE", null);
        var liveSaved = contents.save(liveDraft.id(), new ArticleInput(liveDraft.version(), liveDraft.slug(), "Live Cat Article", "", "# Live Cat Article\n\nBody", List.of(), null, "live-cat"));
        contents.publish(liveSaved.id(), new VersionInput(liveSaved.version(), null, true));

        // Published then unpublished article in unpub-cat
        var unpubDraft = contents.create("ARTICLE", null);
        var unpubSaved = contents.save(unpubDraft.id(), new ArticleInput(unpubDraft.version(), unpubDraft.slug(), "Unpub Cat Article", "", "# Unpub Cat Article\n\nBody", List.of(), null, "unpub-cat"));
        var unpubPub = contents.publish(unpubSaved.id(), new VersionInput(unpubSaved.version(), null, true));
        contents.unpublish(unpubPub.id(), new VersionInput(unpubPub.version()));

        // Published then trashed article in trashed-cat
        var trashedDraft = contents.create("ARTICLE", null);
        var trashedSaved = contents.save(trashedDraft.id(), new ArticleInput(trashedDraft.version(), trashedDraft.slug(), "Trashed Cat Article", "", "# Trashed Cat Article\n\nBody", List.of(), null, "trashed-cat"));
        var trashedPub = contents.publish(trashedSaved.id(), new VersionInput(trashedSaved.version(), null, true));
        trash.trash(trashedPub.id(), new VersionInput(trashedPub.version()));

        // Published articles for monthly category filtering: 2 in months-cat-a, 1 in months-cat-b
        var monthA1 = contents.create("ARTICLE", null);
        var monthA1Saved = contents.save(monthA1.id(), new ArticleInput(monthA1.version(), monthA1.slug(), "Month A1", "", "# Month A1\n\nBody", List.of(), null, "months-cat-a"));
        contents.publish(monthA1Saved.id(), new VersionInput(monthA1Saved.version(), null, true));

        var monthA2 = contents.create("ARTICLE", null);
        var monthA2Saved = contents.save(monthA2.id(), new ArticleInput(monthA2.version(), monthA2.slug(), "Month A2", "", "# Month A2\n\nBody", List.of(), null, "months-cat-a"));
        contents.publish(monthA2Saved.id(), new VersionInput(monthA2Saved.version(), null, true));

        var monthB1 = contents.create("ARTICLE", null);
        var monthB1Saved = contents.save(monthB1.id(), new ArticleInput(monthB1.version(), monthB1.slug(), "Month B1", "", "# Month B1\n\nBody", List.of(), null, "months-cat-b"));
        contents.publish(monthB1Saved.id(), new VersionInput(monthB1Saved.version(), null, true));

        // Omitted type returns full catalog including empty/draft/unpublished/trashed categories
        mvc.perform(get("/api/v1/public/categories"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].name", hasItems(
                "未分类", "empty-cat", "draft-cat", "live-cat", "unpub-cat", "trashed-cat", "months-cat-a", "months-cat-b")));

        // type=ARTICLE returns only categories with PUBLISHED articles
        mvc.perform(get("/api/v1/public/categories").param("type", "ARTICLE"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[*].name", hasItems("live-cat", "months-cat-a", "months-cat-b")))
            .andExpect(jsonPath("$[*].name", not(hasItem("empty-cat"))))
            .andExpect(jsonPath("$[*].name", not(hasItem("draft-cat"))))
            .andExpect(jsonPath("$[*].name", not(hasItem("unpub-cat"))))
            .andExpect(jsonPath("$[*].name", not(hasItem("trashed-cat"))));

        // type=POST / THOUGHT return empty list because posts have no category
        mvc.perform(get("/api/v1/public/categories").param("type", "POST"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", hasSize(0)));

        mvc.perform(get("/api/v1/public/categories").param("type", "THOUGHT"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", hasSize(0)));

        // Blank or invalid type returns 400 VALIDATION_FAILED
        mvc.perform(get("/api/v1/public/categories").param("type", ""))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mvc.perform(get("/api/v1/public/categories").param("type", "INVALID"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // GET /api/v1/public/contents/months filters monthly counts by category
        mvc.perform(get("/api/v1/public/contents/months")
                .param("type", "ARTICLE")
                .param("category", "months-cat-a"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", hasSize(1)))
            .andExpect(jsonPath("$[0].count").value(2));

        mvc.perform(get("/api/v1/public/contents/months")
                .param("type", "ARTICLE")
                .param("category", "months-cat-b"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", hasSize(1)))
            .andExpect(jsonPath("$[0].count").value(1));

        mvc.perform(get("/api/v1/public/contents/months")
                .param("type", "ARTICLE")
                .param("category", "empty-cat"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", hasSize(0)));
    }
}
