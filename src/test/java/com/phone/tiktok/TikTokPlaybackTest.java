package com.phone.adb;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class TikTokPlaybackTest {
    @Test void refusesToTapOrRecordOnSearchResults() {
        var device=new PlaybackDevice();device.search=true;
        assertThrows(IllegalStateException.class,()->new TikTokPlayback(device).prepare());
        assertTrue(device.commands.isEmpty());
    }
    @Test void holdsThePausedSeekBarReadsItsTotalTimeAndConfirmsZeroPosition() throws Exception {
        var device=new PlaybackDevice();
        var prepared=new TikTokPlayback(device).prepare();
        assertEquals(12,prepared.durationSeconds());assertTrue(prepared.fromStart());assertTrue(prepared.paused());
        assertEquals(1,device.commands.size());assertEquals("swipe",device.commands.get(0).get(1));
    }
    static class PlaybackDevice implements TikTokDevice {
        boolean search;volatile boolean holding,finished;
        List<List<String>> commands=Collections.synchronizedList(new ArrayList<>());
        public String source(){
            if(search)return "<hierarchy><n class='android.widget.EditText' text='search'/></hierarchy>";
            return "<hierarchy><n resource-id='app:id/cn1' text='0'/>"
                    +(holding?"<n resource-id='app:id/r70' text='00:12'/>":"")
                    +"<n class='android.widget.SeekBar' bounds='[20,1800][1060,1850]' range-min='0' range-max='10000' range-current='"+(finished?0:5000)+"'/></hierarchy>";
        }
        public String shell(String... args){commands.add(List.of(args));holding=true;try{Thread.sleep(350);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}finally{holding=false;finished=true;}return "";}
        public int width(){return 1080;}public int height(){return 1920;}public String currentPackage(){return DeviceProfiles.TIKTOK;}
        public void activate(String name){fail("Unexpected launch");}public byte[] screenshot(){throw new UnsupportedOperationException();}public void close(){}
    }
}
