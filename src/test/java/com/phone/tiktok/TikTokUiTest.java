package com.phone.adb;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TikTokUiTest {
    @Test void readsTikTokSeparateTotalTimeInsteadOfNormalizedSeekRange() {
        var ui=new TikTokUi("<hierarchy><n resource-id='app:id/dcw' text='00:01'/><n text='/'/>"
                +"<n resource-id='app:id/r70' text='00:12'/><n class='android.widget.SeekBar' range-max='10000.0'/></hierarchy>");
        assertEquals(12,ui.durationSeconds());
        assertEquals(-1,new TikTokUi("<hierarchy><n class='android.widget.SeekBar' range-max='10000.0'/></hierarchy>").durationSeconds());
        assertEquals(3723,new TikTokUi("<hierarchy><n text='00:01 / 01:02:03'/></hierarchy>").durationSeconds());
    }
    @Test void readsSingleFollowerProfileInsteadOfTreatingItAsLoadingFailure() {
        var ui=new TikTokUi("<hierarchy><n text='@user9081209615850'/><n text='7'/><n text='Following'/>"
                + "<n text='1'/><n text='Follower'/><n text='0'/><n text='Likes'/><n text='No videos yet'/></hierarchy>");
        var profile=ui.profile("user9081209615850");
        assertEquals("1",profile.get("fans_count")); assertEquals("7",profile.get("follow_count"));
        assertEquals("0",profile.get("likes_count")); assertEquals("0",profile.get("works_count"));
        assertEquals(1,new TikTokUi("<hierarchy><n text='Follower 1'/></hierarchy>").count("Followers"));
        assertEquals(1,new TikTokUi("<hierarchy><n text='1 Like'/></hierarchy>").count("Likes"));
    }
    @Test void handlesBidiIsolationAroundUsernamesWithoutChangingCommentEmoji() {
        var ui = new TikTokUi("<hierarchy><n text='\u200e\u2068@same.user\u2069'/><n text='粉丝 12'/><n text='关注 3'/></hierarchy>");
        assertEquals("same.user", ui.profile("same.user").get("id"));
        assertEquals("\u200e\u2068@same.user\u2069", TikTokUi.label(ui.nodes().get(1)));
    }

    @Test void readsCurrentProfileNicknameAndUnlabelledBioButton() {
        var ui = new TikTokUi("<hierarchy><n class='android.widget.Button' resource-id='com.zhiliaoapp.musically:id/kdt' text='三上悠亜'/>"
                + "<n text='@yua_mikami'/><n text='关注 72'/><n text='粉丝 5M'/><n text='78.8M'/>"
                + "<n text='Likes' bounds='[610,372][748,396]'/><n class='android.widget.Button' text='真实简介' bounds='[416,492][663,519]'/>"
                + "<n content-desc='Videos' bounds='[0,600][540,660]'/></hierarchy>");
        var profile = ui.profile("yua_mikami");
        assertEquals("三上悠亜", profile.get("nickname")); assertEquals("真实简介", profile.get("signature"));
        assertEquals("-1", profile.get("works_count"));
    }
    @Test void repairsLegacyUiAutomatorEmojiWithoutDecodingMarkupEntities() {
        var ui = new TikTokUi("<hierarchy><n text='&#55358;&#56621; &amp; &#60;tag&#62;'/></hierarchy>");
        assertEquals("🤭 & <tag>", TikTokUi.label(ui.nodes().get(1)));
        assertDoesNotThrow(() -> new TikTokUi("<hierarchy><n text='&#55358; &#0;'/></hierarchy>"));
    }
    @Test void readsEnglishProfileAndChecksExactIdentity() {
        var ui = new TikTokUi("<hierarchy><n text='@same.user'/><n><n text='120'/><n text='Following'/></n>"
                + "<n><n text='2.4K'/><n text='Followers'/></n><n><n text='10M'/><n text='Likes'/></n>"
                + "<n text='Posts 2'/><n resource-id='com.zhiliaoapp.musically:id/bio' text='Public bio'/></hierarchy>");
        var info = ui.profile("@same.user");
        assertEquals("2400", info.get("fans_count")); assertEquals("120", info.get("follow_count"));
        assertEquals("2", info.get("works_count")); assertEquals("Public bio", info.get("signature"));
        assertThrows(IllegalStateException.class, () -> ui.profile("same.user2"));
    }

    @Test void missingPostCountRemainsUnknownRatherThanZero() {
        var ui = new TikTokUi("<hierarchy><n text='@some.user'/><n text='粉丝 12'/><n text='关注 3'/></hierarchy>");
        assertEquals("-1", ui.profile("some.user").get("works_count"));
    }

    @Test void roundedPostCountersAreNotExactTotals() {
        var ui=new TikTokUi("<hierarchy><n text='@same.user'/><n text='粉丝 12'/><n text='关注 3'/><n text='Posts 1.2K'/></hierarchy>");
        assertEquals("1200",ui.profile("same.user").get("works_count"));assertEquals(false,ui.profile("same.user").get("works_count_exact"));
    }

    @Test void repostsEmptyStateNeverClaimsTheAccountHasZeroAuthoredWorks() {
        var ui=new TikTokUi("<hierarchy><n text='@same.user'/><n text='粉丝 12'/><n text='关注 3'/>"
                +"<n content-desc='Reposted videos' selected='true'/><n text='No videos yet'/></hierarchy>");
        assertEquals("-1",ui.profile("same.user").get("works_count"));
        assertEquals("not_displayed",ui.profile("same.user").get("works_count_source"));
    }

    @Test void handlesChineseAndEnglishCountsAndStableVideoLinks() {
        assertEquals(24000, TikTokUi.number("2.4 万")); assertEquals(12345, TikTokUi.number("12,345"));
        assertEquals(1200000, TikTokUi.number("1.2M")); assertEquals(-1, TikTokUi.number("评论"));
        assertEquals("1234567890123456789", TikTokUi.videoId("https://www.tiktok.com/@u/video/1234567890123456789?x=1"));
        assertEquals("", TikTokUi.videoId("https://vm.tiktok.com/short/"));
    }

    @Test void refusesXmlEntities() {
        assertThrows(IllegalStateException.class, () -> new TikTokUi("<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///secret'>]><x>&e;</x>"));
    }

    @Test void flatProfileCountersUseNearestValueAndNonBreakingSpaces() {
        var ui = new TikTokUi("<hierarchy><n text='@same.user'/><n text='3'/><n text='Following'/>"
                + "<n text='2.4 万'/><n text='Followers'/><n text='9'/><n text='Likes'/></hierarchy>");
        assertEquals("24000", ui.profile("same.user").get("fans_count"));
        assertEquals("3", ui.profile("same.user").get("follow_count"));
        assertEquals("9", ui.profile("same.user").get("likes_count"));
    }

    @Test void extractsCommentsWithoutMistakingReplyButtonsForBodies() {
        var ui = new TikTokUi("<hierarchy><row><n resource-id='com.zhiliaoapp.musically:id/user_name' text='用户甲'/>"
                + "<n resource-id='com.zhiliaoapp.musically:id/comment_text' text='真实评论'/><n text='回复'/></row></hierarchy>");
        var rows = TikTokCrawler.parseComments(ui);
        assertEquals(1, rows.size()); assertEquals("真实评论", rows.get(0).get("text"));
        assertEquals("用户甲", rows.get(0).get("nickname"));
    }

    @Test void readsCurrentObfuscatedCommentRowsWithButtonAuthors() {
        var ui = new TikTokUi("<hierarchy><row><n class='android.widget.Button' resource-id='com.zhiliaoapp.musically:id/title' text='User'/>"
                + "<n class='android.widget.TextView' resource-id='com.zhiliaoapp.musically:id/d0g' text='Actual comment'/>"
                + "<nested><n resource-id='com.zhiliaoapp.musically:id/cqa' text='2d ago'/><n text='Reply'/></nested></row></hierarchy>");
        var rows = TikTokCrawler.parseComments(ui);
        assertEquals(1, rows.size()); assertEquals("User", rows.get(0).get("nickname"));
        assertEquals("Actual comment", rows.get(0).get("text")); assertEquals("2d ago", rows.get(0).get("time"));
    }
    @Test void defersBottomRowUntilItsTimeLabelIsVisible() {
        var ui = new TikTokUi("<hierarchy><row><n resource-id='com.zhiliaoapp.musically:id/title' text='User'/>"
                + "<n resource-id='com.zhiliaoapp.musically:id/d0g' text='Clipped row'/></row></hierarchy>");
        assertTrue(TikTokCrawler.parseComments(ui).isEmpty());
    }

    @Test void readsImageCommentAndTextReplyWithoutUsingLikeButtonAsItsBody() {
        var ui=new TikTokUi("<hierarchy><row><n resource-id='x:id/title' text='Image user'/>"
                +"<frame><frame><n class='android.widget.ImageView' resource-id='x:id/cnt' bounds='[89,817][239,967]'/></frame></frame>"
                +"<n class='android.widget.Button' resource-id='x:id/is3' content-desc='Like or undo like'/>"
                +"<n resource-id='x:id/cqa' text='10-21'/><n text='Reply'/></row>"
                +"<row><n resource-id='x:id/title' text='Reply user'/><n resource-id='x:id/d0g' text='🥰'/><n resource-id='x:id/cqa' text='10-21'/></row></hierarchy>");
        var rows=TikTokCrawler.parseComments(ui);assertEquals(2,rows.size());
        assertEquals("[图片/动图评论]",rows.get(0).get("text"));assertEquals("Image user",rows.get(0).get("nickname"));
        assertEquals("image_or_gif",rows.get(0).get("media_type"));assertEquals("🥰",rows.get(1).get("text"));
    }

    @Test void accessibilityActionsCannotCreateACommentWithoutABody() {
        var ui=new TikTokUi("<hierarchy><row><n class='android.widget.Button' text='User'/>"
                +"<n class='android.widget.Button' resource-id='x:id/is3' content-desc='Like or undo like'/>"
                +"<n class='android.widget.TextView' text='10-21'/><n text='Reply'/></row></hierarchy>");
        assertTrue(TikTokCrawler.parseComments(ui).isEmpty());
    }

    @Test void textAndImageInTheSameCommentRemainOneRow() {
        var ui=new TikTokUi("<hierarchy><row><n resource-id='x:id/title' text='User'/><n resource-id='x:id/d0g' text='Caption'/>"
                +"<frame><n class='android.widget.ImageView' resource-id='x:id/cnt' bounds='[89,817][239,967]'/></frame>"
                +"<n resource-id='x:id/cqa' text='10-21'/></row></hierarchy>");
        var rows=TikTokCrawler.parseComments(ui);assertEquals(1,rows.size());assertEquals("Caption",rows.get(0).get("text"));
        assertEquals("image_or_gif",rows.get(0).get("media_type"));
    }
}
