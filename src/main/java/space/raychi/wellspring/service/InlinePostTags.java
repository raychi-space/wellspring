package space.raychi.wellspring.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Code;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Heading;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.Node;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;

/**
 * Extracts inline #tag tokens from post Markdown while ignoring headings, code blocks,
 * inline code, raw HTML, and link destinations/anchors.
 */
public final class InlinePostTags {
    private static final Parser MARKDOWN =
            Parser.builder().extensions(List.of(TablesExtension.create())).build();
    private static final Pattern HASHTAG = Pattern.compile("(?<=^|[\\s，。！？；：（）【】《》“”‘’、])#([^\\s#,!?;:()\\[\\]{}<>\"'，。！？；：（）【】《》“”‘’、]+)");
    private static final String TRAILING_PUNCTUATION = ".,!?;:()[]{}<>\"'，。！？；：（）【】《》“”‘’、";

    private InlinePostTags() {}

    public static List<String> extract(String markdown) {
        if (markdown == null || markdown.isBlank()) return List.of();
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        Node root = MARKDOWN.parse(markdown);
        root.accept(new AbstractVisitor() {
            @Override public void visit(Heading heading) {}
            @Override public void visit(FencedCodeBlock block) {}
            @Override public void visit(IndentedCodeBlock block) {}
            @Override public void visit(Code code) {}
            @Override public void visit(HtmlBlock htmlBlock) {}
            @Override public void visit(HtmlInline htmlInline) {}
            @Override public void visit(Link link) {}

            @Override
            public void visit(Text text) {
                String literal = text.getLiteral();
                if (literal == null || !literal.contains("#")) return;
                Matcher matcher = HASHTAG.matcher(literal);
                while (matcher.find()) {
                    String candidate = trimTrailingPunctuation(matcher.group(1));
                    if (!candidate.isEmpty()) tags.add(candidate);
                }
            }
        });
        return new ArrayList<>(tags);
    }

    private static String trimTrailingPunctuation(String token) {
        int end = token.length();
        while (end > 0 && TRAILING_PUNCTUATION.indexOf(token.charAt(end - 1)) >= 0) {
            end--;
        }
        return token.substring(0, end).trim();
    }
}
