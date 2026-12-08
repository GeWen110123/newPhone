package com.phone.adb;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评论区"到底"判定的回归测试。
 *
 * <p>现场问题：界面已经显示"没有更多了"，程序却识别不到并继续空滚，最后判"评论尚未采集完成"、
 * 整轮中止重跑同一个视频。原因是旧 xpath 用 {@code @text='没有更多了'} 精确匹配，
 * 且排除了评论列表容器（flq/fpk/k39）的整棵子树——底部提示恰好就在列表里。</p>
 */
class CommentEndDetectionTest {

    private static NodeList match(String hierarchy) throws Exception {
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new ByteArrayInputStream(hierarchy.getBytes(StandardCharsets.UTF_8)));
        return (NodeList) XPathFactory.newInstance().newXPath()
                .evaluate(VideoCommentsFetcher.END_TIPS_XPATH, doc, XPathConstants.NODESET);
    }

    /** 提示位于评论列表容器内，仍必须命中（旧实现就是在这里失效）。 */
    @Test
    void endTipInsideCommentListIsDetected() throws Exception {
        String xml = "<hierarchy>"
                + "<node resource-id='com.ss.android.ugc.aweme:id/flq'>"
                + "  <node resource-id='com.ss.android.ugc.aweme:id/content' text='普通评论'/>"
                + "  <node text='没有更多了'/>"
                + "</node></hierarchy>";
        assertEquals(1, match(xml).getLength());
    }

    /** 抖音不同版的文案都要覆盖。 */
    @Test
    void alternativeEndTextsAreDetected() throws Exception {
        for (String tip : new String[]{"没有更多了", "暂时没有更多了", "没有更多评论了", "已显示全部评论", "已加载全部"}) {
            String xml = "<hierarchy><node><node text='" + tip + "'/></node></hierarchy>";
            assertEquals(1, match(xml).getLength(), "应命中: " + tip);
        }
    }

    /** 无无障碍 text、只有 content-desc 时也要命中。 */
    @Test
    void contentDescEndTipIsDetected() throws Exception {
        String xml = "<hierarchy><node><node content-desc='暂时没有更多了'/></node></hierarchy>";
        assertEquals(1, match(xml).getLength());
    }

    /** 评论正文/视频简介里恰好写了"没有更多了"，不能被当成列表到底。 */
    @Test
    void commentBodyAndDescriptionAreIgnored() throws Exception {
        String body = "<hierarchy><node resource-id='com.ss.android.ugc.aweme:id/flq'>"
                + "<node resource-id='com.ss.android.ugc.aweme:id/content' text='没有更多了'/></node></hierarchy>";
        assertEquals(0, match(body).getLength());

        String desc = "<hierarchy><node>"
                + "<node resource-id='com.ss.android.ugc.aweme:id/descCon'><node text='没有更多了'/></node>"
                + "</node></hierarchy>";
        assertEquals(0, match(desc).getLength());
    }

    /** 旧实现里把评论区容器整体排除的写法已移除。 */
    @Test
    void oldContainerExclusionIsGone() {
        assertFalse(VideoCommentsFetcher.END_TIPS_XPATH.contains("'com.ss.android.ugc.aweme:id/flq'"),
                "不应再排除评论列表容器 flq");
        assertFalse(VideoCommentsFetcher.END_TIPS_XPATH.contains("'com.ss.android.ugc.aweme:id/fpk'"));
        assertFalse(VideoCommentsFetcher.END_TIPS_XPATH.contains("'com.ss.android.ugc.aweme:id/k39'"));
        assertTrue(VideoCommentsFetcher.END_TIPS_XPATH.contains("contains(@text,'没有更多')"),
                "需要包含匹配以覆盖多种文案");
    }
}
