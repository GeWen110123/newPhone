package com.phone.adb;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Same collection layout as Douyin, isolated under phone.profile/tiktok. */
public final class TikTokPaths {
    public static final List<String> AREAS=List.of("images","touxiang","video","videosDir","zhuye");
    private TikTokPaths() { }
    public static void initialize(Path root) throws IOException {
        for(String area:AREAS) Files.createDirectories(root.resolve(area));
    }
    public static Path area(Path root,String area) throws IOException {
        if(!AREAS.contains(area)) throw new IllegalArgumentException("Unknown TikTok output area");
        return Files.createDirectories(root.resolve(area));
    }
    public static Path profile(Path root,String area,String uuid) throws IOException {
        if(!Set.of("touxiang","zhuye").contains(area)) throw new IllegalArgumentException("Not a profile image area");
        UUID.fromString(uuid);
        return area(root,area).resolve(uuid+"_profile_screen.png");
    }
    public static Path screenshot(Path root,int index,long timestamp) throws IOException {
        return area(root,"images").resolve(String.format("screenshot_%03d_%d.png",index,timestamp));
    }
    public static Path videoDirectory(Path root,String username) throws IOException {
        Path base=area(root,"video").toAbsolutePath().normalize();
        Path directory=base.resolve(TikTokIdentity.username(username)).normalize();
        if(!directory.startsWith(base) || directory.equals(base)) throw new IllegalArgumentException("Invalid video account directory");
        return Files.createDirectories(directory);
    }
    public static Path comments(Path root,String serial,String rawId) throws IOException {
        String id=TikTokIdentity.videoKey(rawId).substring("tiktok:".length());
        return area(root,"videosDir").resolve("comments_"+(serial+"_"+id).replaceAll("[^a-zA-Z0-9_-]","_")+".json");
    }
}
