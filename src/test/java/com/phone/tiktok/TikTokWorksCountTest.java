package com.phone.adb;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class TikTokWorksCountTest {
    String previousWait,previousTimeout;
    @BeforeEach void fast(){previousWait=System.getProperty("TIKTOK_WORKS_COUNT_SCROLL_WAIT_MS");previousTimeout=System.getProperty("TIKTOK_WORKS_COUNT_TIMEOUT_SECONDS");System.setProperty("TIKTOK_WORKS_COUNT_SCROLL_WAIT_MS","0");System.setProperty("TIKTOK_WORKS_COUNT_TIMEOUT_SECONDS","1");}
    @AfterEach void restore(){restore("TIKTOK_WORKS_COUNT_SCROLL_WAIT_MS",previousWait);restore("TIKTOK_WORKS_COUNT_TIMEOUT_SECONDS",previousTimeout);}
    static void restore(String key,String value){if(value==null)System.clearProperty(key);else System.setProperty(key,value);}

    static String html(String user,String stats){return "<html><script type='application/json' id='__UNIVERSAL_DATA_FOR_REHYDRATION__'>{\"__DEFAULT_SCOPE__\":{\"webapp.user-detail\":{\"userInfo\":{\"user\":{\"uniqueId\":\""+user+"\"},"+stats+"}}}}</script></html>";}
    @Test void readsExactStatsV2ForTheVerifiedPublisher(){assertEquals(12345,TikTokProfileStats.parse(html("same.user","\"statsV2\":{\"videoCount\":\"12345\"}"),"same.user").orElseThrow().value());}
    @Test void readsZeroAndLegacyStatsWithoutInventingMissingCounters(){
        assertEquals(0,TikTokProfileStats.parse(html("same.user","\"stats\":{\"videoCount\":0}"),"same.user").orElseThrow().value());
        assertTrue(TikTokProfileStats.parse(html("same.user","\"stats\":{\"heartCount\":123}"),"same.user").isEmpty());
        assertTrue(TikTokProfileStats.parse(html("same.user","\"stats\":{\"videoCount\":\"1.2K\"}"),"same.user").isEmpty());
    }
    @Test void ignoresChallengePagesWrongPublishersAndUnrelatedNumbers(){
        assertTrue(TikTokProfileStats.parse("<html>Please wait... SlardarWAF</html>","same.user").isEmpty());
        assertTrue(TikTokProfileStats.parse(html("another","\"stats\":{\"videoCount\":5}"),"same.user").isEmpty());
        assertTrue(TikTokProfileStats.parse("<script>{\"videoCount\":5}</script>","same.user").isEmpty());
    }
    @Test void readsSigiStateOnlyWhenUserAndStatsKeysMatch(){
        String page="<script id=\"SIGI_STATE\">{\"UserModule\":{\"users\":{\"42\":{\"uniqueId\":\"same.user\"}},\"stats\":{\"42\":{\"videoCount\":5}}}}</script>";
        assertEquals(5,TikTokProfileStats.parse(page,"same.user").orElseThrow().value());
    }
    @Test void countsFiveFullyVisibleCoversOnlyAfterConfirmingNoForwardScrollTwice() throws Exception {
        var device=new Grid(false,List.of(new int[]{0,1,2,3,4}));
        var count=count(device).orElseThrow();assertEquals(5,count.value());assertEquals("adb_complete_single_page_grid",count.source());assertEquals(2,device.forwardCalls);
    }
    @Test void countsAllAbsolutePositionsWithOverlapAndRestoresTheTop() throws Exception {
        var device=new Grid(true,List.of(new int[]{0,1,2},new int[]{2,3,4},new int[]{4,5}));
        assertEquals(6,count(device).orElseThrow().value());assertEquals(0,device.page);assertTrue(device.backwardCalls>0);
    }
    @Test void incompletePagesOrMissingIndicesNeverBecomeTotals() throws Exception {
        var ambiguous=new Grid(false,List.of(new int[]{0,1,2},new int[]{3,4,5}));
        assertTrue(count(ambiguous).isEmpty());assertEquals(0,ambiguous.page);
        var gap=new Grid(true,List.of(new int[]{0,1},new int[]{3,4}));
        assertTrue(count(gap).isEmpty());assertEquals(0,gap.page);
        var loading=new Grid(false,List.of(new int[]{0,1}));loading.loading=true;
        assertTrue(count(loading).isEmpty());
    }
    @Test void stopsOnlyAfterProvingMoreThanOneHundredDistinctSlots() throws Exception {
        var pages=new ArrayList<int[]>();for(int i=0;i<60;i++)pages.add(new int[]{i*2,i*2+1,i*2+2});
        var device=new Grid(true,pages);var result=count(device).orElseThrow();
        assertEquals(101,result.value());assertTrue(result.capped());assertEquals("adb_grid_limit",result.source());
        assertTrue(device.forwardCalls<pages.size()-1);assertEquals(0,device.page);
    }
    @ParameterizedTest
    @ValueSource(ints={99,100})
    void countsThroughTheRealEndAtOrBelowOneHundred(int actual) throws Exception {
        var pages=new ArrayList<int[]>();
        for(int i=0;i<actual;i+=2){int length=Math.min(3,actual-i);int[] slots=new int[length];for(int j=0;j<length;j++)slots[j]=i+j;pages.add(slots);}
        var device=new Grid(true,pages);var result=count(device).orElseThrow();
        assertEquals(actual,result.value());assertFalse(result.capped());assertEquals("adb_grid_positions",result.source());
        assertTrue(device.forwardCalls>=pages.size()+1);assertEquals(0,device.page);
    }
    static Optional<TikTokProfileStats.Count> count(Grid device) throws Exception{return TikTokWorksCounter.count(device,"same.user",new TikTokUi(device.source()),n->n.getAttribute("resource-id").endsWith("/cover"));}
    static class Grid implements TikTokDevice {
        boolean indexed,loading;List<int[]> pages;int page,forwardCalls,backwardCalls;
        Grid(boolean indexed,List<int[]> pages){this.indexed=indexed;this.pages=pages;}
        public String source(){
            StringBuilder xml=new StringBuilder("<hierarchy><n text='@same.user'/><n class='androidx.recyclerview.widget.RecyclerView' collection-columns='3'>");
            int i=0;for(int position:pages.get(page)) {
                int x=(i%3)*300,y=500+(i/3)*450;i++;
                xml.append("<n resource-id='app:id/cover' bounds='[").append(x).append(',').append(y).append("][").append(x+300).append(',').append(y+450).append("]'");
                if(indexed)xml.append(" item-row='").append(position/3).append("' item-column='").append(position%3).append("' item-row-span='1' item-column-span='1'");
                xml.append("/>");
            }
            if(loading)xml.append("<n class='android.widget.ProgressBar'/>");
            return xml.append("</n></hierarchy>").toString();
        }
        public Boolean scrollProfileGrid(boolean forward){if(forward){forwardCalls++;if(page+1>=pages.size())return false;page++;return true;}backwardCalls++;if(page==0)return false;page--;return true;}
        public int width(){return 900;}public int height(){return 1600;}public String currentPackage(){return DeviceProfiles.TIKTOK;}
        public String shell(String... args){throw new AssertionError("Only the profile grid should be scrolled");}public void activate(String name){throw new AssertionError();}public byte[] screenshot(){throw new AssertionError();}public void close(){}
    }
}
