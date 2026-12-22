package com.windsoft.shipyard.service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.util.regex.Matcher;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

/** 生成 Simple 索引，按 pip 选中的文件校验入库。 */
@Service
public class WheelhouseIndex {
    private static final Pattern PROJECT = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern WHEEL = Pattern.compile("[A-Za-z0-9_.]+-[A-Za-z0-9_.+!]+-(?:[0-9][A-Za-z0-9_.]*-)?[A-Za-z0-9_.]+-[A-Za-z0-9_.]+-[A-Za-z0-9_.]+\\.whl");
    private final PythonDependencyRepository repository;
    private final URI upstream;
    private final List<WheelhouseIndex> indexes = new ArrayList<>();

    @org.springframework.beans.factory.annotation.Autowired
    public WheelhouseIndex(PythonDependencyRepository repository,
            @Value("${app.wheelhouse.upstream:https://pypi.org/simple/}") String primary,
            @Value("${app.wheelhouse.mirrors:}") String mirrors) {
        this(repository, primary);
        Set<URI> seen = new HashSet<>();
        seen.add(upstream);
        for (String base : mirrors.split(",")) {
            if (base.trim().isEmpty()) continue;
            WheelhouseIndex mirror = new WheelhouseIndex(repository, base.trim());
            if (seen.add(mirror.upstream)) indexes.add(mirror);
        }
    }
    // pip 先请求项目索引再取文件。短期保留已审核的候选地址，避免每个文件都重复请求完整项目页。
    private final Map<String, Candidate> recent = new LinkedHashMap<String, Candidate>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Candidate> eldest) {
            return size() > 8192;
        }
    };

    public WheelhouseIndex(PythonDependencyRepository repository, String base) {
        indexes.add(this);
        this.repository = repository;
        this.upstream = URI.create(base.endsWith("/") ? base : base + "/");
        if (upstream.getHost() == null || upstream.getUserInfo() != null || upstream.getQuery() != null
                || upstream.getFragment() != null || !("https".equals(upstream.getScheme())
                || ("http".equals(upstream.getScheme()) && "127.0.0.1".equals(upstream.getHost())))) {
            throw new IllegalArgumentException("Wheelhouse 上游必须是 HTTPS Simple 索引地址");
        }
    }

    // 构建工具只暂存，避免把源码声明的依赖直接发布到公共 pip 索引。
    void stageTool(String name, String file, String sha, Path target) throws IOException {
        if (Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw new IOException("构建依赖文件冲突");
        IOException last = null;
        for (WheelhouseIndex site : indexes) {
            try { site.stageOne(name, file, sha, target); return; }
            catch (IOException error) { Files.deleteIfExists(target); last = error; }
        }
        throw new IOException("各源均无法取得指定构建依赖 " + file, last);
    }

    private void stageOne(String name, String file, String sha, Path target) throws IOException {
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null || !lease.autoPull || !matches(name, file)) throw new IOException("构建依赖不允许回源");
            Candidate tool = remote(name).get(file);
            if (tool == null || !tool.sha.equals(sha)) throw new IOException("构建依赖已变更");
            try (OutputStream out = Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW)) {
                if (!fetch(tool.url, out, PythonDependencyRepository.MAX_PACKAGE)) throw new IOException("上游构建依赖不可用");
            }
            if (!ProjectResourceStorage.hash(target).equals(sha)) throw new IOException("构建依赖摘要不符");
            PythonPackageArchive.inspect(target, file);
        }
    }

    public static String project(String name) {
        if (name.length() > 200) return null;
        String normalized = PythonPackageArchive.normalize(name);
        return PROJECT.matcher(normalized).matches() ? normalized : null;
    }

    private static boolean matches(String name, String file) {
        return file.length() <= 255 && WHEEL.matcher(file).matches()
                && name.equals(project(file.substring(0, file.indexOf('-'))));
    }

    /** 根目录只列本地 Wheel 项目。 */
    public String projects() throws IOException {
        Set<String> names = new TreeSet<>();
        for (PythonDependencyRepository.PackageInfo item : repository.packages()) {
            String name = project(item.getName());
            if (!PythonDependencyRepository.derived(item) && "WHEEL".equals(item.getType()) && name != null && matches(name, item.getFileName())) names.add(name);
        }
        StringBuilder links = new StringBuilder();
        for (String name : names) links.append("<a href=\"").append(name).append("/\">").append(name).append("</a>\n");
        return links.toString();
    }

    /** 默认按包名本地优先。补齐入口在允许联网时同时列出其他版本与平台。 */
    public String links(String name, boolean online, boolean expand) throws IOException {
        Map<String, Candidate> files = new LinkedHashMap<>();
        for (PythonDependencyRepository.PackageInfo item : repository.packagesFor(name)) {
            if (!PythonDependencyRepository.derived(item) && "WHEEL".equals(item.getType()) && matches(name, item.getFileName())) {
                files.put(item.getFileName() + "/" + item.getSha256(), new Candidate(item.getSha256(), null, item.getRequiresPython()));
            }
        }
        if (online && (files.isEmpty() || expand)) {
            IOException failure = null;
            Set<String> seen = new HashSet<>();
            for (WheelhouseIndex site : indexes) {
                try {
                    site.remote(name).forEach((file, candidate) -> {
                        if (seen.add(file)) files.putIfAbsent(file + "/" + candidate.sha, candidate);
                    });
                } catch (IOException error) { failure = error; }
            }
            if (files.isEmpty() && failure != null) throw failure;
        }
        StringBuilder links = new StringBuilder();
        files.forEach((key, candidate) -> {
            String file = key.substring(0, key.indexOf('/'));
            links.append("<a href=\"").append(candidate.sha).append('/').append(file)
                    .append("#sha256=").append(candidate.sha).append('"');
            if (!candidate.python.isEmpty()) links.append(" data-requires-python=\"")
                    .append(HtmlUtils.htmlEscape(candidate.python)).append('"');
            links.append('>').append(file).append("</a>\n");
        });
        return links.toString();
    }

    // pip may be called by a container whose parent already holds the collection lock.
    private final Object[] downloads = java.util.stream.IntStream.range(0, 64)
            .mapToObj(i -> new Object()).toArray();

    /** 调用方持有目录租约，按摘要合并同一资源的并发下载。 */
    public Path wheel(String name, String sha, String file, boolean online) throws IOException {
        if (!matches(name, file) || !sha.matches("[a-f0-9]{64}")) return null;
        Path local = repository.findWheel(sha, file);
        if (local != null || !online) return local;
        synchronized (downloads[sha.hashCode() & 63]) {
            IOException failure = null;
            for (WheelhouseIndex site : indexes) {
                try {
                    Path result = site.fetchWheel(name, sha, file);
                    if (result != null) return result;
                } catch (IOException error) { failure = error; }
            }
            if (failure != null) throw failure;
            return null;
        }
    }

    private Path fetchWheel(String name, String sha, String file) throws IOException {
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null || !lease.autoPull) return null;
            Path local = repository.findWheel(sha, file);
            if (local != null) return local;
            Candidate selected;
            synchronized (recent) { selected = recent.get(file); }
            if (selected == null || !sha.equals(selected.sha) || System.nanoTime() - selected.created > 60_000_000_000L) {
                selected = remote(name).get(file);
            }
            if (selected == null || !sha.equals(selected.sha)) return null;
            Path dir = Files.createTempDirectory(lease.resources.getParent(), ".pip-");
            Path tmp = dir.resolve(file);
            try {
                try (OutputStream output = Files.newOutputStream(tmp)) {
                    if (!fetch(selected.url, output, PythonDependencyRepository.MAX_PACKAGE)) return null;
                }
                repository.ingestUpstream(tmp, file, sha, upstreamHost(), selected.url.getRawAuthority());
                return repository.findWheel(sha, file);
            } finally {
                Files.deleteIfExists(tmp);
                Files.deleteIfExists(dir);
            }
        }
    }

    private boolean fetch(URI uri, OutputStream output, long limit) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Accept", uri.getPath().endsWith("/") ? "text/html" : "*/*");
        connection.setRequestProperty("User-Agent", "Shipyard-Wheelhouse/1");
        try {
            int status = connection.getResponseCode();
            if (status == 404) return false;
            if (status != 200 || connection.getContentLengthLong() > limit) throw new IOException("上游响应不可用");
            try (InputStream stream = connection.getInputStream()) {
                ProjectResourceStorage.copy(stream, output, limit);
            }
            return true;
        } finally { connection.disconnect(); }
    }

    private static final Pattern ANCHOR = Pattern.compile("(?i)<a\\b[^>]{0,2048}>\\s{0,64}([a-z0-9_.-]{1,200})\\s{0,64}</a>");
    private static final Pattern SEPARATOR = Pattern.compile("[-_.]+");
    private String catalog;
    private long refreshed;

    // Simple 根页可能包含上百万个链接。分块提取包名，避免将整个页面构造成 DOM。
    private synchronized String catalog() throws IOException {
        if (catalog != null && System.nanoTime() - refreshed < 900_000_000_000L) return catalog;
        HttpURLConnection connection = (HttpURLConnection) upstream.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("Accept", "text/html");
        connection.setRequestProperty("Accept-Encoding", "gzip");
        connection.setRequestProperty("User-Agent", "Shipyard-Wheelhouse/2");
        try {
            if (connection.getResponseCode() != 200) throw new IOException("无法获取上游包名目录");
            StringBuilder names = new StringBuilder("\n");
            try (InputStream input = connection.getInputStream();
                 Reader reader = new InputStreamReader("gzip".equalsIgnoreCase(connection.getContentEncoding())
                         ? new GZIPInputStream(input) : input, StandardCharsets.UTF_8)) {
                char[] buffer = new char[65536];
                StringBuilder chunk = new StringBuilder();
                int total = 0;
                for (int count; (count = reader.read(buffer)) != -1;) {
                    if ((total += count) > 128 * 1024 * 1024) throw new IOException("上游包名目录过大");
                    chunk.append(buffer, 0, count);
                    Matcher matcher = ANCHOR.matcher(chunk);
                    int end = 0;
                    while (matcher.find()) {
                        names.append(SEPARATOR.matcher(matcher.group(1).toLowerCase(Locale.ROOT)).replaceAll("-")).append('\n');
                        end = matcher.end();
                        if (names.length() > 32 * 1024 * 1024) throw new IOException("上游包名目录过大");
                    }
                    chunk.delete(0, Math.max(end, chunk.length() - 3072));
                }
            }
            if (names.length() == 1) throw new IOException("上游未提供可搜索的包名目录");
            catalog = names.toString();
            refreshed = System.nanoTime();
            return catalog;
        } finally { connection.disconnect(); }
    }

    public List<String> suggest(String query) throws IOException {
        String key = PythonPackageArchive.normalize(query.trim());
        Set<String> names = new LinkedHashSet<>();
        int reached = 0;
        for (WheelhouseIndex site : indexes) {
            try { names.addAll(site.suggestOne(query)); reached++; }
            catch (IOException ignored) { /* retain matches from other indexes */ }
        }
        if (reached == 0) throw new IOException("所有上游包名目录均不可用");
        return names.stream().sorted(Comparator.comparingInt(n -> n.equals(key) ? 0 : n.startsWith(key) ? 1 : 2))
                .limit(100).collect(java.util.stream.Collectors.toList());
    }

    private List<String> suggestOne(String query) throws IOException {
        String key = PythonPackageArchive.normalize(query.trim());
        if (key.isEmpty() || key.length() > 200 || !key.matches("[a-z0-9-]+"))
            throw new IllegalArgumentException("请输入包名或部分包名");
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null || !lease.autoPull) throw new IllegalArgumentException("请先允许自动拉取");
            String names = catalog();
            Set<String> prefix = new LinkedHashSet<>(), contains = new LinkedHashSet<>();
            if (names.contains("\n" + key + "\n")) prefix.add(key);
            for (int i = names.indexOf(key); i >= 0 && prefix.size() < 100;) {
                int start = names.lastIndexOf('\n', i) + 1, end = names.indexOf('\n', i);
                if (start == i) prefix.add(names.substring(start, end));
                else if (contains.size() < 100) contains.add(names.substring(start, end));
                i = names.indexOf(key, end + 1);
            }
            prefix.addAll(contains);
            return new ArrayList<>(prefix).subList(0, Math.min(prefix.size(), 100));
        }
    }

    public String upstreamHost() { return upstream.getRawAuthority(); }

    public List<Map<String, String>> search(String query) throws IOException {
        return search(query, false);
    }

    public List<Map<String, String>> search(String query, boolean includeSources) throws IOException {
        return merged(query, includeSources, "", new ArrayList<>(), new ArrayList<>());
    }

    public Map<String,Object> candidates(String query, String version) throws IOException {
        List<String> reached = new ArrayList<>(), failures = new ArrayList<>();
        List<Map<String,String>> rows = merged(query, true, version, reached, failures);
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("files", rows);
        result.put("upstream", String.join("、", reached));
        result.put("failedSources", failures);
        return result;
    }

    private List<Map<String,String>> merged(String query, boolean sources, String version,
                                            List<String> reached, List<String> failures) throws IOException {
        Map<String,Map<String,String>> rows = new LinkedHashMap<>();
        Map<String,Set<String>> hashes = new HashMap<>();
        for (WheelhouseIndex site : indexes) {
            try {
                List<Map<String,String>> found = site.searchOne(query, sources);
                reached.add(site.upstreamHost());
                for (Map<String,String> row : found) {
                    String file = row.get("fileName"), sha = row.get("sha256");
                    if (!version.isEmpty() && !version.equalsIgnoreCase(row.getOrDefault("sourceVersion", file.split("-", 3)[1]))) continue;
                    hashes.computeIfAbsent(file, key -> new HashSet<>()).add(sha);
                    Map<String,String> first = rows.computeIfAbsent(file + "/" + sha, key -> row);
                    first.merge("indexes", site.upstreamHost(), (left, right) -> left + "、" + right);
                }
            } catch (IOException error) { failures.add(site.upstreamHost()); }
        }
        if (reached.isEmpty()) throw new IOException("上游查询失败 " + String.join("、", failures));
        for (Map<String,String> row : rows.values()) {
            if (hashes.get(row.get("fileName")).size() > 1) row.put("conflict", "true");
        }
        return new ArrayList<>(rows.values());
    }

    private List<Map<String, String>> searchOne(String query, boolean includeSources) throws IOException {
        String name = project(query.trim());
        if (name == null) throw new IllegalArgumentException("请输入完整的 Python 包名");
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null || !lease.autoPull) throw new IllegalArgumentException("请先允许自动拉取");
            List<Map<String, String>> result = new ArrayList<>();
            remote(name, includeSources).forEach((file, candidate) -> {
                Map<String, String> row = new LinkedHashMap<>();
                row.put("fileName", file);
                row.put("downloadHost", candidate.url.getRawAuthority());
                Matcher source = SOURCE.matcher(file);
                if (source.matches()) row.put("sourceVersion", source.group(2));
                row.put("sha256", candidate.sha);
                row.put("requiresPython", candidate.python);
                result.add(row);
            });
            Collections.reverse(result);
            return result;
        }
    }

    public void collect(String file, String sha) throws IOException {
        String name = project(file.split("-", 2)[0]);
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null || !lease.autoPull) throw new IllegalArgumentException("请先允许自动拉取");
            if (name == null || wheel(name, sha, file, true) == null)
                throw new IllegalArgumentException("未找到匹配的 Wheel，请重新搜索");
        }
    }

    private static final Pattern SOURCE = Pattern.compile("([A-Za-z0-9_.-]+)-([A-Za-z0-9_.+!]+)\\.(?:tar\\.gz|zip)");

    /** 管理端按上游文件名和摘要重新确认来源。源码仅入库，不在服务进程执行。 */
    public void collectSource(String file, String sha) throws IOException {
        IOException last = null;
        for (WheelhouseIndex site : indexes) {
            try { if (site.collectSourceOne(file, sha)) return; }
            catch (IOException error) { last = error; }
        }
        if (last != null) throw last;
        throw new IllegalArgumentException("各源均无匹配摘要的源码，请重新搜索");
    }

    private boolean collectSourceOne(String file, String sha) throws IOException {
        Matcher match = SOURCE.matcher(file);
        if (file.length() > 255 || !match.matches() || !sha.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("源码文件名或摘要无效");
        String name = project(match.group(1));
        if (name == null) throw new IllegalArgumentException("源码包名无效");
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null || !lease.autoPull) throw new IllegalArgumentException("请先允许自动拉取");
            Candidate source = remote(name, true).get(file);
            if (source == null || !sha.equals(source.sha)) return false;
            Path tmp = Files.createTempFile(lease.resources.getParent(), ".source-", ".tmp");
            try {
                try (OutputStream out = Files.newOutputStream(tmp)) {
                    if (!fetch(source.url, out, PythonDependencyRepository.MAX_PACKAGE)) throw new IOException("上游源码已下架");
                }
                repository.ingestUpstream(tmp, file, sha, upstreamHost(), source.url.getRawAuthority());
                return true;
            } finally { Files.deleteIfExists(tmp); }
        }
    }

    private Map<String, Candidate> remote(String name) throws IOException {
        return remote(name, false);
    }

    private Map<String, Candidate> remote(String name, boolean includeSources) throws IOException {
        URI page = upstream.resolve(name + "/");
        Map<String, Candidate> result = new LinkedHashMap<>();
        ByteArrayOutputStream html = new ByteArrayOutputStream();
        if (!fetch(page, html, 16 * 1024 * 1024)) return result;
        for (Element link : Jsoup.parse(html.toString("UTF-8")).select("a[href]:not([data-yanked])")) {
            URI url;
            try { url = page.resolve(link.attr("href")); }
            catch (IllegalArgumentException malformed) { continue; }
            if (!allowed(url) || url.getFragment() == null || !url.getFragment().matches("sha256=[a-f0-9]{64}")) continue;
            String path = url.getPath();
            String file = path.substring(path.lastIndexOf('/') + 1);
            if (file.length() > 255) continue;
            Matcher source = SOURCE.matcher(file);
            boolean sdist = includeSources && source.matches() && name.equals(project(source.group(1)));
            if ((sdist || matches(name, file)) && url.toString().length() <= 4096 && link.attr("data-requires-python").length() <= 1024) {
                result.putIfAbsent(file, new Candidate(url.getFragment().substring(7), url, link.attr("data-requires-python")));
            }
        }
        synchronized (recent) { result.forEach((file, candidate) -> { if (file.endsWith(".whl")) recent.put(file, candidate); }); }
        return result;
    }

    private boolean allowed(URI url) {
        if (url.getHost() == null || !upstream.getScheme().equals(url.getScheme())) return false;
        return upstream.getRawAuthority().equalsIgnoreCase(url.getRawAuthority())
                || ("pypi.org".equalsIgnoreCase(upstream.getHost()) && "files.pythonhosted.org".equalsIgnoreCase(url.getRawAuthority()));
    }

    private static final class Candidate {
        final long created = System.nanoTime();
        final String sha;
        final URI url;
        final String python;
        Candidate(String sha, URI url, String python) {
            this.sha = sha;
            this.url = url;
            this.python = python == null ? "" : python;
        }
    }
}
