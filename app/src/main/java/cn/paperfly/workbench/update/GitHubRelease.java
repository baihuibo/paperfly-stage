package cn.paperfly.workbench.update;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Stable Android releases published by the project's public GitHub repository. */
final class GitHubRelease {
    private static final String REPOSITORY = "baihuibo/paperfly-stage";
    static final String PAGE = "https://github.com/" + REPOSITORY + "/releases/latest";
    static final URI LATEST = URI.create("https://api.github.com/repos/" + REPOSITORY + "/releases/latest");
    private static final Pattern VERSION =
            Pattern.compile("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})");

    private GitHubRelease() {}

    static UpdateRelease parse(String body, String installedVersion) throws Exception {
        JSONObject release = new JSONObject(body);
        if (release.getBoolean("draft") || release.getBoolean("prerelease")) return null;
        String tag = release.getString("tag_name");
        Matcher published = VERSION.matcher(tag.startsWith("v") ? tag.substring(1) : "");
        UpdateRelease.require(published.matches(), "GitHub 发布标签不是正式版本");
        Matcher installed = VERSION.matcher(installedVersion);
        UpdateRelease.require(installed.matches(), "当前版本不支持 GitHub 正式版更新");
        if (compare(published, installed) <= 0) return null;

        String version = published.group();
        String filename = "OpenWorkbench-" + version + "-public-debug.apk";
        URI url = URI.create("https://github.com/" + REPOSITORY + "/releases/download/" + tag + "/" + filename);
        JSONArray assets = release.getJSONArray("assets");
        JSONObject apk = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i);
            if (!filename.equals(asset.optString("name"))) continue;
            UpdateRelease.require(apk == null, "GitHub 发布包含重复安装包");
            apk = asset;
        }
        UpdateRelease.require(apk != null && "uploaded".equals(apk.optString("state")), "GitHub 发布缺少 Android 安装包");
        UpdateRelease.require(url.toString().equals(apk.getString("browser_download_url")), "GitHub 安装包地址无效");
        String digest = apk.getString("digest");
        UpdateRelease.require(digest.startsWith("sha256:"), "GitHub 安装包缺少 SHA-256 校验值");
        return UpdateRelease.fromGitHub(version, release.optString("body", ""), url,
                UpdateRelease.integer(apk, "size"), digest.substring(7));
    }

    static URI downloadRedirect(String location) {
        UpdateRelease.require(location != null, "GitHub 下载重定向缺少地址");
        URI target;
        try {
            target = URI.create(location);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("GitHub 下载跳转地址无效");
        }
        UpdateRelease.require("https".equals(target.getScheme())
                && "release-assets.githubusercontent.com".equals(target.getHost())
                && (target.getPort() == -1 || target.getPort() == 443)
                && target.getUserInfo() == null && target.getFragment() == null
                && target.getRawPath().startsWith("/github-production-release-asset/")
                && target.normalize().equals(target), "GitHub 下载跳转目标无效");
        return target;
    }

    private static int compare(Matcher first, Matcher second) {
        for (int i = 1; i <= 3; i++) {
            int result = Integer.compare(Integer.parseInt(first.group(i)), Integer.parseInt(second.group(i)));
            if (result != 0) return result;
        }
        return 0;
    }
}
