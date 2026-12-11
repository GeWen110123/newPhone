package com.phone.adb;

import org.w3c.dom.Element;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/** TikTok's total-time label appears while holding its paused seek bar. */
final class TikTokPlayback {
    record Prepared(int durationSeconds,boolean fromStart,boolean paused,boolean held) { }
    private final TikTokDevice device;
    TikTokPlayback(TikTokDevice device){this.device=device;}

    Prepared prepare() throws Exception {
        TikTokUi ui=page();
        if(!ui.videoPage())throw new IllegalStateException("当前不是 TikTok 视频播放页，未执行暂停或录屏");
        Optional<Element> seek=seek(ui);
        if(seek.isEmpty()) {
            device.shell("input","tap",Integer.toString(device.width()/2),Integer.toString(device.height()/2));
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            do{Thread.sleep(200);ui=page();seek=seek(ui);}while(seek.isEmpty() && System.nanoTime()<until);
        }
        int duration=ui.durationSeconds();
        if(seek.isEmpty())return new Prepared(duration,false,false,false);
        String held=device.holdSeekStart();
        if(held!=null) {
            ui=new TikTokUi(held);
            if(!ui.videoPage()){device.releaseSeek();throw new IllegalStateException("按住滑动条后未保留视频播放页");}
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(ui.durationSeconds()<=0 && System.nanoTime()<until){Thread.sleep(150);ui=page();}
            boolean fromStart=seek(ui).map(TikTokPlayback::atStart).orElse(false);
            if(ui.durationSeconds()<=0){device.releaseSeek();throw new IllegalStateException("TikTok 滑动条总时长未确认，未开始录屏");}
            return new Prepared(ui.durationSeconds(),fromStart,true,true);
        }
        int[] box=bounds(seek.get());int y=(box[1]+box[3])/2;
        int x=box[0]+(box[2]-box[0])/2;
        try {
            double min=Double.parseDouble(seek.get().getAttribute("range-min")),max=Double.parseDouble(seek.get().getAttribute("range-max"));
            double current=Double.parseDouble(seek.get().getAttribute("range-current"));
            if(max>min)x=box[0]+(int)((box[2]-box[0])*Math.max(0,Math.min(1,(current-min)/(max-min))));
        }catch(NumberFormatException ignored){}
        int start=Math.max(box[0]+2,Math.min(box[2]-2,x));
        FutureTask<String> gesture=new FutureTask<>(()->device.shell("input","swipe",Integer.toString(start),Integer.toString(y),Integer.toString(box[0]+2),Integer.toString(y),"2200"));
        Thread thread=new Thread(gesture,"tiktok-seek-to-start");thread.setDaemon(true);thread.start();
        try {
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            do {
                ui=page();int visible=ui.durationSeconds();if(visible>0)duration=visible;
                if(gesture.isDone())break;
                Thread.sleep(100);
            }while(System.nanoTime()<until);
            gesture.get(5,TimeUnit.SECONDS);
        }finally{if(!gesture.isDone())gesture.cancel(true);}
        ui=page();
        boolean atStart=seek(ui).map(TikTokPlayback::atStart).orElse(false);
        return new Prepared(duration,atStart,true,false);
    }

    static boolean atStart(TikTokUi ui){return ui.nodes().stream().filter(n->n.getAttribute("class").contains("SeekBar")).findFirst().map(TikTokPlayback::atStart).orElse(false);}

    private TikTokUi page(){
        TikTokUi ui=new TikTokUi(device.source());
        if(!ui.videoPage())throw new IllegalStateException("TikTok 播放页在暂停/拖动时发生变化，停止录屏");
        return ui;
    }
    private Optional<Element> seek(TikTokUi ui){return ui.nodes().stream().filter(n->n.getAttribute("class").contains("SeekBar") && bounds(n)[1]>device.height()/2).findFirst();}
    private static boolean atStart(Element node){
        try{double min=Double.parseDouble(node.getAttribute("range-min")),max=Double.parseDouble(node.getAttribute("range-max")),current=Double.parseDouble(node.getAttribute("range-current"));return max>min && current-min<=Math.max(1,(max-min)*.003);}
        catch(NumberFormatException ignored){return false;}
    }
    private static int[] bounds(Element n){Matcher m=Pattern.compile("\\[(\\d+),(\\d+)]\\[(\\d+),(\\d+)]").matcher(n.getAttribute("bounds"));return m.matches()?new int[]{Integer.parseInt(m.group(1)),Integer.parseInt(m.group(2)),Integer.parseInt(m.group(3)),Integer.parseInt(m.group(4))}:new int[4];}
}
