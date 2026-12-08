package cn.paperfly.workbench.update;

import static org.junit.Assert.*;

import java.net.URI;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class GitHubReleaseTest {
    private static final String VERSION = "1.10.2";
    private static final String NAME = "OpenWorkbench-" + VERSION + "-public-debug.apk";
    private static final String DOWNLOAD = "https://github.com/baihuibo/paperfly-stage/releases/download/v" + VERSION + "/" + NAME;
    private static final String SHA256 = "a".repeat(64);

    private JSONObject apk() throws Exception {
        return new JSONObject().put("name", NAME).put("browser_download_url", DOWNLOAD)
                .put("state", "uploaded").put("size", 1024).put("digest", "sha256:" + SHA256);
    }

    private JSONObject release() throws Exception {
        return new JSONObject().put("tag_name", "v" + VERSION).put("draft", false).put("prerelease", false)
                .put("body", "更新说明").put("assets", new JSONArray().put(apk()));
    }

    private UpdateRelease parse(JSONObject value) throws Exception {
        return GitHubRelease.parse(value.toString(), "1.9.9");
    }

    @Test public void findsStableApkAndRequiresHigherInstalledVersionCode() throws Exception {
        UpdateRelease selected = parse(release());
        assertEquals(VERSION, selected.version);
        assertEquals(1024, selected.size);
        assertEquals(SHA256, selected.sha256);
        assertEquals(URI.create(DOWNLOAD), selected.url);
        assertEquals("更新说明", selected.notes);
        assertTrue(selected.matchesArchive(VERSION, 205, 204));
        assertFalse(selected.matchesArchive(VERSION, 204, 204));
        assertFalse(selected.matchesArchive(VERSION, 203, 204));
        assertFalse(selected.matchesArchive("1.10.3", 205, 204));
    }

    @Test public void skipsSameOlderDraftAndPrereleaseMetadata() throws Exception {
        assertNull(GitHubRelease.parse(release().toString(), VERSION));
        assertNull(GitHubRelease.parse(release().toString(), "2.0.0"));
        assertNull(parse(release().put("draft", true)));
        assertNull(parse(release().put("prerelease", true)));
        assertThrows(Exception.class, () -> parse(release().put("tag_name", "v1.10.3-rc.1")));
    }

    @Test public void rejectsMissingDuplicateOrUnverifiedApk() throws Exception {
        assertThrows(Exception.class, () -> parse(release().put("assets", new JSONArray())));
        assertThrows(Exception.class, () -> parse(release().put("assets", new JSONArray().put(apk()).put(apk()))));
        for (Object[] item : new Object[][]{
                {"name", "other.apk"}, {"state", "new"}, {"size", UpdateRelease.MAX_APK_BYTES + 1},
                {"digest", "sha256:abc"}, {"digest", JSONObject.NULL},
                {"browser_download_url", DOWNLOAD.replace("/baihuibo/", "/another-owner/")},
                {"browser_download_url", DOWNLOAD.replace("https:", "http:")},
                {"browser_download_url", DOWNLOAD + "?extra=1"}
        }) {
            JSONObject invalid = release().put("assets", new JSONArray().put(apk().put((String) item[0], item[1])));
            assertThrows(Exception.class, () -> parse(invalid));
        }
    }

    @Test public void followsOnlyGitHubReleaseCdnWithHttpsAndSignedQuery() {
        String path = "/github-production-release-asset/145784175/asset";
        String legitimate = "https://release-assets.githubusercontent.com" + path + "?signature=example";
        assertEquals(URI.create(legitimate), GitHubRelease.downloadRedirect(legitimate));
        for (String url : new String[]{null, path, legitimate.replace("https:", "http:"),
                legitimate.replace(".com", ".com.evil.test"), legitimate.replace(".com", ".com:8080"),
                legitimate.replace("://", "://account@"), legitimate + "#fragment",
                legitimate.replace(path, "/elsewhere/asset"),
                legitimate.replace(path, "/github-production-release-asset/../elsewhere")}) {
            assertThrows(IllegalArgumentException.class, () -> GitHubRelease.downloadRedirect(url));
        }
    }
}
