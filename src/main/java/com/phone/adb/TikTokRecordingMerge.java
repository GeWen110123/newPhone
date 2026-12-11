package com.phone.adb;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Decode each input with its own clock; Android and padded segments have different time bases. */
final class TikTokRecordingMerge {
    private TikTokRecordingMerge() { }
    static void merge(List<Path> parts,Path result,int seconds) throws Exception {
        if(seconds<=0 || parts.size()!=(seconds+29)/30)throw new IllegalArgumentException("TikTok 录屏分段数量与目标时长不一致");
        String ffmpeg=AndroidCollector.setting("FFMPEG_PATH",DouyinPathUtils.resolve("ffmpeg","bin","ffmpeg.exe"));
        List<String> command=new ArrayList<>(List.of(ffmpeg,"-y","-filter_complex_threads","2"));
        for(Path part:parts){command.add("-i");command.add(part.toString());}
        StringBuilder filter=new StringBuilder(),inputs=new StringBuilder();
        for(int i=0;i<parts.size();i++) {
            int length=Math.min(30,seconds-i*30);
            filter.append('[').append(i).append(":v]fps=30,setsar=1,tpad=stop_mode=clone:stop_duration=").append(length)
                    .append(",trim=duration=").append(length).append(",settb=AVTB,setpts=PTS-STARTPTS[v").append(i).append("]; ");
            inputs.append("[v").append(i).append(']');
        }
        filter.append(inputs).append("concat=n=").append(parts.size()).append(":v=1:a=0[out]");
        command.addAll(List.of("-filter_complex",filter.toString(),"-map","[out]","-an","-r","30","-t",Integer.toString(seconds),
                "-c:v","libx264","-preset","veryfast","-crf","18","-threads","4","-pix_fmt","yuv420p","-video_track_timescale","90000","-movflags","+faststart",result.toString()));
        Process process=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(Path.of(result+".merge.log").toFile()).start();
        try {
            if(!process.waitFor(Math.max(120L,seconds*2L+30),TimeUnit.SECONDS) || process.exitValue()!=0)throw new IllegalStateException("TikTok 录屏合并失败，详见 "+result+".merge.log");
            RecordingIntegrity.verify(result,seconds);
        }finally{if(process.isAlive())process.destroyForcibly();}
    }
}
