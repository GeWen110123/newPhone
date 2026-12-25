package com.phone.adb;

import org.w3c.dom.*;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.*;

/** TikTok 中英文 UI 解析；只接受页面实际展示的数据，未知计数返回 -1。 */
public final class TikTokUi {
    private final List<Element> nodes = new ArrayList<>();

    public TikTokUi(String source) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            NodeList all = factory.newDocumentBuilder().parse(new InputSource(new StringReader(normalizeNumericReferences(source)))).getElementsByTagName("*");
            for (int i = 0; i < all.getLength(); i++) nodes.add((Element) all.item(i));
        } catch (Exception e) { throw new IllegalStateException("无法解析 TikTok UI", e); }
    }

    /** 旧 UiAutomator 会把 emoji 的 UTF-16 两半分别写成 XML 字符引用，标准 XML 解析器不接受它。 */
    static String normalizeNumericReferences(String source) {
        Matcher references = Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);").matcher(source);
        StringBuilder repaired = new StringBuilder();
        int end = 0;
        while (references.find()) {
            if (references.start() < end) continue;
            repaired.append(source, end, references.start());
            int code = referenceCode(references.group(1));
            end = references.end();
            if (code >= 0xD800 && code <= 0xDBFF) {
                Matcher next = Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);").matcher(source);
                next.region(end, source.length());
                if (next.lookingAt()) {
                    int low = referenceCode(next.group(1));
                    if (low >= 0xDC00 && low <= 0xDFFF) {
                        repaired.appendCodePoint(Character.toCodePoint((char) code, (char) low));
                        end = next.end(); continue;
                    }
                }
                repaired.append('\uFFFD');
            } else if (code >= 0xDC00 && code <= 0xDFFF || code < 0x20 && code != 9 && code != 10 && code != 13
                    || code == 0xFFFE || code == 0xFFFF || code > 0x10FFFF || code < 0) repaired.append('\uFFFD');
            else repaired.append(references.group());
        }
        return repaired.append(source, end, source.length()).toString();
    }

    private static int referenceCode(String value) {
        try { return value.startsWith("x") ? Integer.parseInt(value.substring(1), 16) : Integer.parseInt(value); }
        catch (NumberFormatException e) { return -1; }
    }

    public List<Element> nodes() { return List.copyOf(nodes); }

    public boolean requiresVerification() {
        return nodes.stream().map(TikTokUi::label).map(value -> value.toLowerCase(Locale.ROOT))
                .anyMatch(value -> value.contains("verify captcha") || value.contains("verify to continue")
                        || value.contains("drag the puzzle piece") || value.contains("请完成验证")
                        || value.contains("拖动滑块"));
    }
    public static String label(Element node) {
        String text = node.getAttribute("text").trim();
        return text.isEmpty() ? node.getAttribute("content-desc").trim() : text;
    }

    /** TikTok 在搜索用户名两侧加入双向文本隔离符；只对身份字段移除，不改变评论中的 emoji。 */
    public static String handleLabel(Element node) { return label(node).replaceAll("\\p{Cf}", "").trim(); }

    public String byId(String... suffixes) {
        for (String suffix : suffixes) for (Element node : nodes) {
            if (node.getAttribute("resource-id").endsWith(":id/" + suffix) && !label(node).isEmpty()) return label(node);
        }
        return "";
    }

    public String username() {
        String named = byId("unique_id", "user_unique_id", "profile_unique_id");
        if (!named.isBlank()) {
            try { return TikTokIdentity.username(named); } catch (IllegalArgumentException ignored) { }
        }
        for (Element node : nodes) {
            String value = handleLabel(node);
            if (value.matches("@[A-Za-z0-9_.]{1,24}")) return TikTokIdentity.username(value);
        }
        return "";
    }

    public boolean has(String... labels) {
        for (Element node : nodes) for (String value : labels) {
            if (label(node).equalsIgnoreCase(value)) return true;
        }
        return false;
    }

    public long count(String... labels) {
        Set<String> accepted = new LinkedHashSet<>(Arrays.asList(labels));
        for (String name : labels) {
            if (Set.of("followers", "likes", "posts", "videos", "comments").contains(name.toLowerCase(Locale.ROOT))) {
                accepted.add(name.substring(0, name.length() - 1));
            }
        }
        for (Element node : nodes) {
            String text = label(node);
            for (String name : accepted) {
                Matcher combined = Pattern.compile("(?i)^(?:([0-9.,]+[KMB万亿]?)\\s*" + Pattern.quote(name)
                        + "|" + Pattern.quote(name) + "\\s*([0-9.,]+[KMB万亿]?))$").matcher(text);
                if (combined.matches()) return number(combined.group(1) != null ? combined.group(1) : combined.group(2));
                if (!text.equalsIgnoreCase(name) || !(node.getParentNode() instanceof Element parent)) continue;
                for (Node adjacent : new Node[]{node.getPreviousSibling(), node.getNextSibling()}) {
                    if (!(adjacent instanceof Element sibling)) continue;
                    long value = number(label(sibling));
                    if (value >= 0) return value;
                }
                // TextView 计数与标签可能没有共同的直接父节点，用相邻同级文本兜底。
                int index = nodes.indexOf(node);
                if (index > 0) {
                    long value = number(label(nodes.get(index - 1)));
                    if (value >= 0) return value;
                }
            }
        }
        return -1;
    }

    public Map<String, Object> profile(String expected) {
        String username = username();
        if (!TikTokIdentity.username(expected).equals(username)
                || count("Followers", "粉丝") < 0 || count("Following", "关注") < 0) {
            throw new IllegalStateException("尚未确认目标 TikTok 主页: " + expected + "，页面用户名=" + username);
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("id", username); info.put("platform", "tiktok");
        String nickname = byId("nickname", "profile_title", "kdt", "title");
        if (nickname.isBlank()) {
            for (Element node : nodes) {
                String label = label(node);
                if (label.equals("@" + username)) {
                    int index = nodes.indexOf(node);
                    if (index > 0) nickname = label(nodes.get(index - 1));
                    break;
                }
            }
        }
        info.put("nickname", nickname);
        info.put("follow_count", Long.toString(count("Following", "关注")));
        info.put("fans_count", Long.toString(count("Followers", "粉丝")));
        info.put("likes_count", Long.toString(count("Likes", "获赞", "赞")));
        long works = count("Posts", "Videos", "作品", "视频");
        boolean otherTabSelected = nodes.stream().anyMatch(n -> "true".equals(n.getAttribute("selected"))
                && hasLabel(n,"Reposted videos","Reposts","Liked videos","转发","转发作品","喜欢","赞过"));
        if (otherTabSelected) works = -1;
        if (works < 0 && !otherTabSelected && has("No videos yet", "No posts yet", "暂无作品", "还没有发布作品")) works = 0;
        info.put("works_count", Long.toString(works));
        info.put("works_count_source", works < 0 ? "not_displayed" : works == 0 ? "empty_posts_or_counter" : "page_counter");
        boolean rounded=nodes.stream().anyMatch(n -> label(n).matches("(?i)^(?:[0-9.,]+[KMB万亿]\\s*(?:Posts?|Videos?|作品|视频)|(?:Posts?|Videos?|作品|视频)\\s*[0-9.,]+[KMB万亿])$")
                || hasLabel(n,"Posts","Videos","作品","视频") && n.getPreviousSibling() instanceof Element previous
                && label(previous).matches("(?i)^[0-9.,]+[KMB万亿]$"));
        info.put("works_count_exact",works>=0 && !rounded);
        String bio = byId("bio", "signature", "profile_bio");
        if (bio.isBlank()) {
            int countersBottom = nodes.stream().filter(n -> hasLabel(n, "Likes", "Like", "获赞"))
                    .mapToInt(TikTokUi::top).max().orElse(-1);
            int gridTop = nodes.stream().filter(n -> hasLabel(n, "Videos", "视频", "作品"))
                    .mapToInt(TikTokUi::top).filter(y -> y > countersBottom).min().orElse(Integer.MAX_VALUE);
            if (countersBottom >= 0 && gridTop > countersBottom) {
                bio = nodes.stream().filter(n -> "android.widget.Button".equals(n.getAttribute("class"))
                                && n.getAttribute("resource-id").isBlank() && top(n) > countersBottom && top(n) < gridTop)
                        .map(TikTokUi::label).filter(value -> !value.isBlank()).findFirst().orElse("");
            }
        }
        info.put("signature", bio);
        info.put("collected_at", java.time.Instant.now().toString());
        return info;
    }

    private static boolean hasLabel(Element node, String... values) {
        return Arrays.stream(values).anyMatch(value -> label(node).equalsIgnoreCase(value));
    }

    private static int top(Element node) {
        Matcher match = Pattern.compile("\\[\\d+,(\\d+)]").matcher(node.getAttribute("bounds"));
        return match.find() ? Integer.parseInt(match.group(1)) : -1;
    }

    public static long number(String input) {
        if (input == null) return -1;
        Matcher match = Pattern.compile("(?i)^([0-9]+(?:\\.[0-9]+)?)([KMB万亿]?)$")
                .matcher(input.replace(",", "").replaceAll("[\\s\\p{Z}]", "").trim());
        if (!match.matches()) return -1;
        long factor = switch (match.group(2).toUpperCase(Locale.ROOT)) {
            case "K" -> 1_000; case "M" -> 1_000_000; case "B" -> 1_000_000_000;
            case "万" -> 10_000; case "亿" -> 100_000_000; default -> 1;
        };
        try { return new BigDecimal(match.group(1)).multiply(BigDecimal.valueOf(factor)).longValueExact(); }
        catch (ArithmeticException e) { return -1; }
    }

    public static String videoId(String text) {
        Matcher match = Pattern.compile("(?:/video/|/photo/|/embed/|/v/|[?&](?:item_id|aweme_id|share_item_id)=)([0-9]{10,30})(?![0-9])",
                Pattern.CASE_INSENSITIVE).matcher(text == null ? "" : text.replace("&amp;", "&"));
        return match.find() ? match.group(1) : "";
    }

    public int durationSeconds() {
        int direct=clockSeconds(byId("r70","total_time","total_duration","video_duration"));
        if(direct>0)return direct;
        for (Element node : nodes) {
            Matcher match = Pattern.compile("(?:\\d{1,2}:)?\\d{1,2}:\\d{2}\\s*/\\s*((?:\\d{1,2}:)?\\d{1,2}:\\d{2})").matcher(label(node));
            if (match.find()) return clockSeconds(match.group(1));
        }
        return -1;
    }

    private static int clockSeconds(String text) {
        if(!text.matches("(?:\\d{1,2}:)?\\d{1,2}:\\d{2}"))return -1;
        int seconds=0;for(String part:text.split(":"))seconds=seconds*60+Integer.parseInt(part);
        return seconds;
    }

    public boolean videoPage() {
        return !has("Copy link","复制链接","Send to","发送给") && nodes.stream().anyMatch(n->
                n.getAttribute("resource-id").matches(".*:id/(?:long_press_layout|cn1|comment_count)$")
                        || !videoId(label(n)).isEmpty());
    }

    public boolean photoPost() {
        if (!videoPage()) return false;
        return nodes.stream().anyMatch(n -> Pattern.compile("/photo/[0-9]{10,30}(?![0-9])").matcher(label(n)).find())
                || Set.of("photo", "photos", "photo mode", "图片", "照片", "图集")
                .contains(byId("s6a", "photo_mode_label", "photo_indicator").toLowerCase(Locale.ROOT));
    }
}
