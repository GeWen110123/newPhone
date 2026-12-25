package com.phone.module.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.phone.common.exception.CustomException;
import com.phone.module.domain.*;
import com.phone.module.mapper.DataExportMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 将已采集资料与本地原始附件打包；临时文件完成后才向客户端下载。 */
@Service
public class DataExportService {
    private final DataExportMapper mapper;
    private final ObjectMapper json;
    private final Path root;

    public DataExportService(DataExportMapper mapper, ObjectMapper json, @Value("${phone.profile}") String root) {
        this.mapper = mapper;
        this.json = json;
        this.root = Paths.get(root).toAbsolutePath().normalize();
    }

    public ExportArchive exportPerson(String douyinId) throws IOException {
        String id = required(douyinId, "抖音号");
        ExportContents contents = new ExportContents("person", id);
        if (!loadPerson(contents, id)) {
            throw new CustomException("没有找到该人员的已采集数据", 404);
        }
        return writeArchive(contents);
    }

    public ExportArchive exportAddress(String address) throws IOException {
        String target = required(address, "地址");
        ExportContents contents = new ExportContents("address", target);
        List<AddressVideo> addressVideos = mapper.selectAddressVideos(null, target);
        List<Video> videos = mapper.selectVideos(null, target);
        List<AddressAccountContent> interactions = mapper.selectAddressInteractions(null, target);
        List<Comment> comments = mapper.selectComments(null, target);
        if (addressVideos.isEmpty() && videos.isEmpty() && interactions.isEmpty() && comments.isEmpty()) {
            throw new CustomException("没有找到该地址的已采集数据", 404);
        }
        contents.data.put("address/videos.json", videos);
        contents.data.put("address/address-videos.json", addressVideos);
        contents.data.put("address/interactions.json", interactions);
        contents.data.put("address/comments.json", comments);
        videos.forEach(v -> videoFiles(contents, v.getVideoPath(), v.getImagePath(), v.getJsonPath(), v.getContent(), v.getJsonString()));
        addressVideos.forEach(v -> videoFiles(contents, v.getVideoPath(), v.getImagePath(), v.getJsonPath(), v.getContent(), v.getJsonString()));
        commentFiles(contents, comments);
        Set<String> people = new LinkedHashSet<>();
        addressVideos.forEach(v -> addId(people, v.getDouyinId()));
        videos.forEach(v -> addId(people, v.getDouyinId()));
        interactions.forEach(v -> {
            addId(people, v.getDouyinId());
            profileFiles(contents, v.getJsonString());
        });
        comments.forEach(c -> addId(people, c.getUserUid()));
        for (String person : people) {
            loadPerson(contents, person);
        }
        return writeArchive(contents);
    }

    private boolean loadPerson(ExportContents contents, String id) {
        List<Account> accounts = mapper.selectAccounts(id);
        List<Video> videos = mapper.selectVideos(id, null);
        List<AddressVideo> addressVideos = mapper.selectAddressVideos(id, null);
        List<AccountContent> interactions = mapper.selectInteractions(id);
        List<AddressAccountContent> addressInteractions = mapper.selectAddressInteractions(id, null);
        List<Comment> comments = mapper.selectComments(id, null);
        List<AccountContent> following = mapper.selectFollowing(id);
        List<AccountContent> fans = mapper.selectFans(id);
        List<AccountIp> history = mapper.selectIpHistory(id);
        AiPersonaProfile persona = mapper.selectPersona(id);
        if (accounts.isEmpty() && videos.isEmpty() && addressVideos.isEmpty() && interactions.isEmpty()
                && addressInteractions.isEmpty() && comments.isEmpty() && following.isEmpty() && fans.isEmpty()
                && history.isEmpty() && persona == null) {
            return false;
        }
        String directory = "persons/" + (contents.people.size() + 1) + "-" + safeName(id) + "/";
        contents.people.put(id, directory);
        contents.data.put(directory + "personal-info.json", accounts);
        contents.data.put(directory + "ip-history.json", history);
        contents.data.put(directory + "videos.json", videos);
        contents.data.put(directory + "address-videos.json", addressVideos);
        contents.data.put(directory + "interactions.json", interactions);
        contents.data.put(directory + "address-interactions.json", addressInteractions);
        contents.data.put(directory + "comments.json", comments);
        contents.data.put(directory + "ai-persona.json", persona);
        if (persona != null && persona.getContent() != null) {
            contents.text.put(directory + "ai-persona.md", persona.getContent());
        }
        contents.data.put(directory + "social-relations.json", socialRelations(id, following, fans));
        accounts.forEach(a -> {
            profileFiles(contents, a.getJsonString());
            profileFiles(contents, a.getOldString());
        });
        interactions.forEach(a -> profileFiles(contents, a.getJsonString()));
        addressInteractions.forEach(a -> profileFiles(contents, a.getJsonString()));
        following.forEach(a -> profileFiles(contents, a.getJsonString()));
        fans.forEach(a -> profileFiles(contents, a.getJsonString()));
        videos.forEach(v -> videoFiles(contents, v.getVideoPath(), v.getImagePath(), v.getJsonPath(), v.getContent(), v.getJsonString()));
        addressVideos.forEach(v -> videoFiles(contents, v.getVideoPath(), v.getImagePath(), v.getJsonPath(), v.getContent(), v.getJsonString()));
        commentFiles(contents, comments);
        return true;
    }

    private Map<String, Object> socialRelations(String id, List<AccountContent> following, List<AccountContent> fans) {
        Set<String> outgoing = new LinkedHashSet<>();
        Set<String> incoming = new LinkedHashSet<>();
        for (AccountContent row : following) {
            if (id.equals(row.getDouyinId())) addId(outgoing, row.getvUid());
            if (id.equals(row.getvUid())) addId(incoming, row.getDouyinId());
        }
        for (AccountContent row : fans) {
            if (id.equals(row.getDouyinId())) addId(incoming, row.getvUid());
            if (id.equals(row.getvUid())) addId(outgoing, row.getDouyinId());
        }
        outgoing.remove(id);
        incoming.remove(id);
        Set<String> mutual = new LinkedHashSet<>(outgoing);
        mutual.retainAll(incoming);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("followingRecords", following);
        result.put("fanRecords", fans);
        result.put("followingIds", outgoing);
        result.put("followerIds", incoming);
        result.put("mutualFriendIds", mutual);
        return result;
    }

    private void videoFiles(ExportContents contents, String video, String image, String comments,
                            String content, String metadata) {
        // 无录屏路径也进入清单，区分尚未采集和附件丢失。
        contents.files.putIfAbsent(video == null ? "" : video, "video");
        addFile(contents, image, "screenshot");
        addFile(contents, comments, "comment-archive");
        profileFiles(contents, content);
        profileFiles(contents, metadata);
    }

    private void commentFiles(ExportContents contents, List<Comment> comments) {
        comments.forEach(c -> {
            addFile(contents, c.getTouxiang(), "avatar");
            addFile(contents, c.getZhuye(), "profile-screenshot");
            profileFiles(contents,c.getProfileText());
        });
    }

    private void profileFiles(ExportContents contents, String profile) {
        if (profile == null || profile.isBlank()) return;
        try {
            JsonNode node = json.readTree(profile);
            collectProfileFiles(contents, node);
        } catch (IOException ignored) {
            // 旧记录可能不是合法 JSON，原字符串仍完整保留在对应资料文件中。
        }
    }

    private void collectProfileFiles(ExportContents contents, JsonNode node) {
        if (node == null) return;
        if (node.isObject()) {
            node.fields().forEachRemaining(field -> {
                if (field.getValue().isTextual() && Set.of("avatar", "avatar_path", "touxiang", "zhuye",
                        "screenshot_path", "profile_image", "image_path", "capture_snapshot_path", "comment_image_path").contains(field.getKey())) {
                    addFile(contents, field.getValue().asText(), "profile-attachment");
                } else if (field.getValue().isContainerNode()) {
                    collectProfileFiles(contents, field.getValue());
                }
            });
        } else if (node.isArray()) {
            node.forEach(child -> collectProfileFiles(contents, child));
        }
    }

    private static void addFile(ExportContents contents, String path, String kind) {
        if (path != null && !path.isBlank()) contents.files.putIfAbsent(path, kind);
    }

    private ExportArchive writeArchive(ExportContents contents) throws IOException {
        Path temporary = Files.createTempFile("phone-export-", ".zip");
        try {
            try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(temporary)),
                    StandardCharsets.UTF_8)) {
                for (Map.Entry<String, Object> entry : contents.data.entrySet()) {
                    writeEntry(zip, entry.getKey(), json.writerWithDefaultPrettyPrinter().writeValueAsBytes(entry.getValue()));
                }
                for (Map.Entry<String, String> entry : contents.text.entrySet()) {
                    writeEntry(zip, entry.getKey(), entry.getValue().getBytes(StandardCharsets.UTF_8));
                }
                List<Map<String, Object>> files = new ArrayList<>();
                for (Map.Entry<String, String> file : contents.files.entrySet()) {
                    files.add(copyAttachment(zip, file.getKey(), file.getValue(), files.size() + 1));
                }
                Map<String, Object> manifest = new LinkedHashMap<>();
                manifest.put("formatVersion", 1);
                manifest.put("type", contents.type);
                manifest.put("target", contents.target);
                manifest.put("exportedAt", Instant.now().toString());
                manifest.put("persons", contents.people);
                manifest.put("files", files);
                manifest.put("unavailableFileCount", files.stream().filter(f -> !"EXPORTED".equals(f.get("status"))).count());
                writeEntry(zip, "manifest.json", json.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest));
                writeEntry(zip, "说明.txt", ("本包包含已采集的完整记录及本地原始文件，JSON 和文本均为 UTF-8。\n"
                        + "manifest.json 列出人员目录、原路径与包内附件路径，并标明缺失、未采集或不可导出的附件。\n"
                        + "AI 画像保留原有状态和正文，null 表示尚未生成。\n"
                        + "社交关系保留关注/粉丝原记录；mutualFriendIds 仅表示已采集关系中确认的互相关注。\n"
                        + "关注或粉丝列表可能尚未采集完整，空列表不代表现实中没有关系。\n"
                        + "地址导出包含该地址全部视频、评论、互动人员及这些人员的已采集资料；不递归扩展好友。\n"
                        + "远程资源保留原始链接；本地附件仅从配置的采集输出目录读取。\n").getBytes(StandardCharsets.UTF_8));
            }
            return new ExportArchive(temporary, ("person".equals(contents.type) ? "人员-" : "地址-")
                    + safeName(contents.target) + ".zip");
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temporary);
            throw e;
        }
    }

    private Map<String, Object> copyAttachment(ZipOutputStream zip, String source, String kind, int index) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", source);
        result.put("kind", kind);
        if (source.isBlank()) {
            result.put("status", "NO_PATH");
            return result;
        }
        if (source.matches("(?i)^https?://.*")) {
            result.put("status", "EXTERNAL_URL");
            return result;
        }
        Path path;
        try {
            String local = source.replace('\\', '/');
            if (local.startsWith("/profile/")) local = UriUtils.decode(local.substring(9), StandardCharsets.UTF_8);
            path = root.resolve(local).normalize();
            if (!path.startsWith(root) || (Files.exists(path) && !path.toRealPath().startsWith(root.toRealPath()))) {
                result.put("status", "OUTSIDE_OUTPUT_DIRECTORY");
                return result;
            }
        } catch (IllegalArgumentException e) {
            result.put("status", "INVALID_PATH");
            return result;
        }
        if (!Files.isRegularFile(path)) {
            result.put("status", "MISSING");
            return result;
        }
        String destination = "files/" + index + "-" + safeName(path.getFileName().toString());
        try (InputStream input = Files.newInputStream(path)) {
            zip.putNextEntry(new ZipEntry(destination));
            input.transferTo(zip);
            zip.closeEntry();
        }
        result.put("entry", destination);
        result.put("status", "EXPORTED");
        return result;
    }

    private static void writeEntry(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new CustomException(label + "不能为空", 400);
        return value.trim();
    }

    private static void addId(Set<String> ids, String id) {
        if (id != null && !id.isBlank()) ids.add(id.trim());
    }

    private static String safeName(String name) {
        String safe = name.replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", "_")
                .replaceAll("\\.{2,}", "_").replaceAll("^\\.+|\\.+$", "_").trim();
        return safe.isEmpty() ? "data" : safe.substring(0, safe.offsetByCodePoints(0,
                Math.min(safe.codePointCount(0, safe.length()), 80)));
    }

    private static final class ExportContents {
        final String type;
        final String target;
        final Map<String, Object> data = new LinkedHashMap<>();
        final Map<String, String> text = new LinkedHashMap<>();
        final Map<String, String> files = new LinkedHashMap<>();
        final Map<String, String> people = new LinkedHashMap<>();

        ExportContents(String type, String target) {
            this.type = type;
            this.target = target;
        }
    }

    public static final class ExportArchive implements AutoCloseable {
        private final Path path;
        private final String filename;

        ExportArchive(Path path, String filename) {
            this.path = path;
            this.filename = filename;
        }

        public Path getPath() { return path; }
        public String getFilename() { return filename; }
        @Override public void close() throws IOException { Files.deleteIfExists(path); }
    }
}
