package space.raychi.wellspring.dto;

import java.time.Instant;
import java.util.List;

public record SearchResult(List<Hit> hits, Integer nextOffset) {
    public record Hit(
            String id,
            long version,
            String type,
            String title,
            String snippet,
            double score,
            String href,
            String bodyMarkdown,
            Instant publishedAt,
            List<String> tags) {
        public Hit(String id, long version, String type, String title, String snippet, double score, String href) {
            this(id, version, type, title, snippet, score, href, null, null, null);
        }
    }
}
