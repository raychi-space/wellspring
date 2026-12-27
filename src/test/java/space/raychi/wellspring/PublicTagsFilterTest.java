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
}
