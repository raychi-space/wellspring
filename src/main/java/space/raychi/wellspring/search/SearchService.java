package space.raychi.wellspring.search;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import space.raychi.wellspring.api.ApiException;
import space.raychi.wellspring.dto.SearchResult;
import space.raychi.wellspring.dto.SearchResult.Hit;
import space.raychi.wellspring.mapper.SearchVisibilityMapper;

@Service
public class SearchService {
    private final SearchClient client;
    private final SearchState state;
    private final SearchWorker worker;
    private final SearchVisibilityMapper visibility;
    private final ObjectMapper json;

    public SearchService(
            SearchClient client,
            SearchState state,
            SearchWorker worker,
            SearchVisibilityMapper visibility,
            ObjectMapper json) {
        this.client = client;
        this.state = state;
        this.worker = worker;
        this.visibility = visibility;
        this.json = json;
    }

    private static ApiException invalid() {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "请输入 2～200 个字符的关键词，并使用有效的筛选和分页参数。");
    }

    private static ApiException unavailable() {
        return new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "SEARCH_UNAVAILABLE", "搜索暂时不可用，请稍后重试。");
    }

    public SearchResult search(org.springframework.util.MultiValueMap<String, String> input) {
        if (input.values().stream().anyMatch(values -> values.size() != 1)) throw invalid();
        Map<String, String> params = input.toSingleValueMap();
        if (!Set.of("q", "type", "offset", "limit").containsAll(params.keySet())) throw invalid();
        String q = params.getOrDefault("q", "").strip();
        String type = params.get("type");
        int offset, limit;
        try {
            offset = Integer.parseInt(params.getOrDefault("offset", "0"));
            limit = Integer.parseInt(params.getOrDefault("limit", "20"));
        } catch (NumberFormatException ex) {
            throw invalid();
        }
        if (q.codePointCount(0, q.length()) < 2
                || q.length() > 200
                || offset < 0
                || offset > 200000
                || limit < 1
                || limit > 50
                || (type != null && !Set.of("article", "post").contains(type))
                || q.matches(
                        ".*(?<![\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}])[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}](?![\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}]).*"))
            throw invalid();
        JsonNode result;
        try {
            result = client.search(q, type, offset, limit);
        } catch (SearchClient.Failure ex) {
            if (ex.status == 422) throw invalid();
            throw unavailable();
        }
        if (result == null || !result.path("hits").isArray() || result.path("hits").size() > limit)
            throw unavailable();
        List<JsonNode> candidates = new ArrayList<>();
        result.path("hits").forEach(candidates::add);
        var ids =
                candidates.stream()
                        .map(h -> h.path("id").asText())
                        .filter(id -> id.matches("content:[0-9a-f-]{36}"))
                        .distinct()
                        .toList();
        Map<String, Map<String, Object>> visible = new HashMap<>();
        for (var row : visibility.findPublished(ids)) visible.put("content:" + row.get("id"), row);
        List<Hit> hits = new ArrayList<>();
        for (var candidate : candidates) {
            String id = candidate.path("id").asText();
            var current = visible.get(id);
            if (current == null
                    || ((Number) current.get("version")).longValue()
                            != candidate.path("version").asLong()) continue;
            String kind = "ARTICLE".equals(current.get("content_type")) ? "article" : "post";
            if (!kind.equals(candidate.path("type").asText())
                    || (type != null && !type.equals(kind))) continue;
            String title = (String) current.get("public_title");
            if (title == null || title.isBlank())
                title =
                        SearchState.projectionTitle(
                                title,
                                SearchState.plain((String) current.get("generated_title_body")));
            String bodyMarkdown = kind.equals("post") ? (String) current.get("generated_title_body") : null;
            Instant publishedAt = kind.equals("post") ? toInstant(current.get("published_at")) : null;
            List<String> tags = kind.equals("post") ? parseTags((String) current.get("public_tags")) : null;
            String href = kind.equals("article") ? "/writing/" + current.get("slug") : "/posts";
            hits.add(
                    new Hit(
                            id,
                            ((Number) current.get("version")).longValue(),
                            kind,
                            title,
                            candidate.path("snippet").asText(),
                            candidate.path("score").asDouble(),
                            href,
                            bodyMarkdown,
                            publishedAt,
                            tags));
        }
        JsonNode next = result.get("nextOffset");
        Integer nextOffset = next == null || next.isNull() ? null : next.asInt();
        if (nextOffset != null && (nextOffset <= offset || nextOffset > 200000))
            throw unavailable();
        return new SearchResult(hits, nextOffset);
    }


    public Map<String, Object> status() { return state.diagnostics(); }
    public Map<String, Object> export() {
        state.backfill();
        return Map.of("entries", state.entries(state.snapshot()));
    }
    public Map<String, Integer> retry() { return Map.of("requeued", state.requeue()); }
    public Map<String, Object> restore() {
        try { return worker.restore(); }
        catch (SearchClient.Failure ex) { throw unavailable(); }
    }

    private static Instant toInstant(Object raw) {
        if (raw instanceof Instant instant) return instant;
        if (raw instanceof java.util.Date date) return date.toInstant();
        if (raw instanceof java.time.OffsetDateTime odt) return odt.toInstant();
        return null;
    }

    private List<String> parseTags(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return json.readValue(raw, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }
}
