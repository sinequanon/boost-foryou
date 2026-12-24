package com.rubenmayayo.reddit.foryou;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;
import android.webkit.CookieManager;
import com.rubenmayayo.reddit.MyApplication;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Home "For You" for Boost, after Apollo-Reborn's ApolloForYouFeed.
 *
 * Reddit's For You feed (launched 2026-10-28) has no Data API endpoint; the
 * website loads it as server-rendered HTML fragments:
 *   GET https://www.reddit.com/svc/shreddit/feeds/interest-home-feed
 *       ?feed=for-you&render-mode=partial[&after=base64("t3_<id>")]
 *
 * Boost requests Home as GET https://oauth.reddit.com/<sort>?... (a bare sort
 * path, never used by subreddit/user/multi listings). Only the /hot request is
 * swapped — Home's default sort — so the sort spinner doubles as the switch:
 * Hot is For You, Best/New/Rising/... stay the native front page. When a /hot
 * request comes through, we fetch the fragment, pull the ordered post IDs,
 * hydrate them with one /api/info call, reorder the children to the For You
 * order, and hand JRAW a normal Listing JSON. JRAW never learns the response
 * was swapped.
 *
 * The fragment personalizes off the reddit.com web session cookie. We send
 * the in-app WebView CookieManager's cookies, falling back to a stored copy;
 * a fragment that comes back without the "user-logged-in" marker means no
 * usable session, so we open reddit.com in Boost's own WebViewActivity for a
 * normal web sign-in (once per launch) and keep the native feed meanwhile.
 * A working fragment response gets its cookie header persisted, so later
 * launches work without re-opening the browser — Apollo's WebSessionStore
 * design: harvest at sign-in, persist, prompt on first use.
 *
 * Pagination uses a "fy_<fullname>" cursor: the next-page request carries it
 * as `after`, and we decode it back into the fragment's base64 cursor.
 *
 * Reddit applies the user's muted-subreddit filters server-side to its own
 * feeds, and For You slips some muted subs past that. The fragment carries no
 * filter info, so we drop muted-subreddit posts during hydration, the way
 * Apollo's ApolloForYouFeedChildrenExcludingSubreddits step does. The cursor
 * still advances past dropped posts, so the next page continues from there.
 *
 * Off switch: boolean "foryou_enabled" (default true) in the app's default
 * SharedPreferences.
 */
public final class ForYouInterceptor implements Interceptor {

    private static final String PREF_KEY = "foryou_enabled";
    // Apollo-style persisted web session cookie header (ApolloWebSessionStore).
    private static final String PREF_COOKIE = "foryou_web_cookie";
    // adb logcat -s BoostForyou
    private static final String TAG = "BoostForyou";

    // Plain browser UA for every web call: WebView's default carries
    // "; wv)" and reddit serves the anonymous variant of shreddit pages
    // to it, which never carries the logged-in marker.
    private static final String WEB_UA = "Mozilla/5.0 (X11; Linux x86_64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/131.0.0.0 Safari/537.36";

    // Apollo's regexes, ported verbatim from ApolloForYouFeedModel.m.
    // "<shreddit-post" + whitespace: never matches <shreddit-post-flair etc.;
    // <shreddit-ad-post> never matches. Attribute values are HTML-escaped, so
    // a literal '>' cannot appear inside one.
    private static final Pattern POST_TAG = Pattern.compile("<shreddit-post\\s([^>]*)>");
    // Whitespace-anchored so post-id= / author-id= / subreddit-id= never match.
    private static final Pattern POST_ID = Pattern.compile("(?:^|\\s)id=\"(t3_[a-z0-9]+)\"");
    private static final Pattern PROMOTED =
            Pattern.compile("(?:^|\\s)(?:promoted|is-promoted)(?:[\\s=]|$)");

    // After a failed fragment/info call, go native for a while so a 429 or an
    // expired web session does not turn into a retry storm (Apollo's
    // failure-hold idea).
    private static volatile long holdUntil = 0L;
    // Apollo pops a login window when For You has no session; do it once per
    // process so a dismissed prompt does not reopen on every page.
    private static volatile boolean promptedWebLogin = false;
    // Cookies in play when the sheet last opened. A later /hot carrying a
    // different set means the user finished the sheet login — retest
    // immediately even inside the cooldown, instead of making the natural
    // "log in, come back, refresh" gesture hit a hold.
    private static volatile String promptBaseline = null;

    // JRAW's own client carries interceptors (which rewrite outgoing
    // headers) and its own cookie jar. The fragment call needs neither,
    // and nothing should touch its headers — one plain client, built once.
    static volatile okhttp3.OkHttpClient webClient;
    static okhttp3.OkHttpClient webClient() {
        okhttp3.OkHttpClient c = webClient;
        if (c == null) {
            synchronized (ForYouInterceptor.class) {
                c = webClient;
                if (c == null) { c = new okhttp3.OkHttpClient(); webClient = c; }
            }
        }
        return c;
    }

    // A fingerprint of the session cookie value — enough to tell the
    // modern JWT form (eyJ…) from a stale or legacy value, without
    // writing the session itself to the log.
    static String sessionProbe(String cookies) {
        if (cookies == null) return "none";
        for (String part : cookies.split("; ")) {
            int eq = part.indexOf('=');
            String name = eq > 0 ? part.substring(0, eq) : part;
            if (name.equals("reddit_session") || name.equals("web_session")) {
                String v = part.substring(eq + 1);
                return name + "=" + v.substring(0, Math.min(8, v.length()))
                        + "... len=" + v.length();
            }
        }
        return "no session cookie";
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        // A bug in this interceptor must degrade to the native feed, never
        // to a broken Home screen.
        try {
            return doIntercept(chain);
        } catch (RuntimeException e) {
            Log.e(TAG, "interceptor bug, falling back to native feed", e);
            return chain.proceed(chain.request());
        }
    }

    Response doIntercept(Chain chain) throws IOException {
        Request req = chain.request();
        HttpUrl url = req.url();
        String host = url.host();
        if (!host.equals("oauth.reddit.com") && !host.equals("www.reddit.com")) {
            return chain.proceed(req);
        }
        // Home's listing paths are bare sorts; every other listing is
        // prefixed (r/…, user/…, /api/…). Swap only /hot, Home's default,
        // so the other sorts remain an escape hatch to the native feed.
        if (!url.encodedPath().equals("/hot")) {
            return chain.proceed(req);
        }
        Log.d(TAG, "home /hot request, after=" + url.queryParameter("after")
                + " jar=" + cookieNames());
        if (!enabled()) { Log.d(TAG, "native: disabled by pref"); return chain.proceed(req); }
        long now = System.currentTimeMillis();
        String cookies = webCookies();
        Log.d(TAG, "web cookies: " + (cookies == null ? "none"
                : cookieNames(cookies) + " (" + cookies.length() + " chars)"));
        Log.d(TAG, "session probe: " + sessionProbe(cookies));
        if (now < holdUntil) {
            if (promptBaseline != null && !promptBaseline.equals(cookies)) {
                Log.d(TAG, "cookies changed since web login — retrying through cooldown");
                holdUntil = 0;
            } else {
                Log.d(TAG, "native: cooling down " + ((holdUntil - now) / 1000L) + "s more");
                return chain.proceed(req);
            }
        }
        promptBaseline = null;

        // 1. Ordered post IDs, from the web fragment.
        String after = url.queryParameter("after");
        String fragmentAfter = null;
        if (after != null && after.startsWith("fy_")) {
            fragmentAfter = base64Standard(after.substring(3));
        }
        String fragmentUrl =
                "https://www.reddit.com/svc/shreddit/feeds/interest-home-feed"
                + "?feed=for-you&render-mode=partial"
                + (fragmentAfter != null ? "&after=" + Uri.encode(fragmentAfter) : "");
        // Clean-room request: JRAW's client sits behind chain.proceed with
        // its own interceptors (which have rewritten outgoing headers
        // before) and its own cookie jar. A fresh client on the app's
        // socket stack sends exactly what we put on it — no OAuth bearer,
        // no jar merge. A plain browser UA: WebView's default carries
        // "; wv)" and reddit serves the anonymous/bot variant of shreddit
        // pages to it, which never carries the logged-in marker.
        Request.Builder fragmentBuilder = new Request.Builder()
                .url(fragmentUrl)
                .header("Accept", "text/html")
                .header("User-Agent", WEB_UA);
        if (cookies != null && cookies.length() > 0) {
            fragmentBuilder.header("Cookie", cookies);
        }
        Request fragmentReq = fragmentBuilder.build();

        String html;
        boolean hasNext;
        try {
            Response fragmentResp = webClient().newCall(fragmentReq).execute();
            int code = fragmentResp.code();
            if (code != 200) {
                Log.d(TAG, "native: fragment HTTP " + code);
                hold(fragmentResp);
                fragmentResp.close();
                return chain.proceed(req);
            }
            applyCookies(fragmentResp);   // rotated session_tracker etc. — must land in the jar before the next refresh
            ResponseBody fb = fragmentResp.body();
            html = fb != null ? fb.string() : "";
            fragmentResp.close();
        } catch (IOException e) {
            // Network trouble on the extra hop: do not fail the feed for it.
            Log.d(TAG, "native: fragment fetch failed: " + e);
            return chain.proceed(req);
        }
        if (!html.contains("<shreddit-post")) {
            Log.d(TAG, "native: fragment has no posts (len=" + html.length() + ")");
            return chain.proceed(req);
        }
        if (!html.contains(" user-logged-in")) {
            // Signed-out or expired web session. Apollo's move is to surface
            // a web sign-in when For You has no session (its feed pops a
            // login window); do the same, and back off briefly — 15s, so the
            // natural next pull-to-refresh after closing the sheet retries.
            Log.d(TAG, "native: no logged-in web session (prompting web login)");
            promptWebLogin(cookies);
            holdUntil = System.currentTimeMillis() + 5000L;
            return chain.proceed(req);
        }
        // Apollo (ApolloWebSessionStore): persist the cookie header that just
        // worked — the logged-in marker is the proof — so a later process
        // launch without live WebView cookies still has a usable session.
        if (cookies != null && cookies.length() > 0) rememberCookie(cookies);
        hasNext = html.contains("interest-home-feed?after=");
        List<String> ids = parseIds(html);
        Log.d(TAG, "fragment ok: len=" + html.length() + " ids=" + ids.size()
                + " hasNext=" + hasNext + " top=" + String.join(",",
                    ids.subList(0, Math.min(6, ids.size()))));
        if (ids.isEmpty()) {
            Log.d(TAG, "native: fragment posts unparsable (cooldown 5min)");
            holdUntil = System.currentTimeMillis() + 300000L;
            return chain.proceed(req);
        }
        // Reddit keeps the first page tiny — 3 warm-up posts, then 25 new
        // ones per follow-up page (matches brealorg's testing on issue #76).
        // The web home quietly keeps paging after the first fragment; do the
        // same (after=base64("t3_<last id>"), max 3 pages) or a refresh
        // swaps in a 3-post stub instead of a screen of stories.
        final int warmCount = ids.size();   // reddit's pinned warm-up block
        int pages = 1;
        while (pages < 3 && ids.size() < 25) {
            String nextCursor = base64Standard("t3_" + ids.get(ids.size() - 1).substring(3));
            Request.Builder nb = new Request.Builder()
                    .url(fragmentUrl + "&after=" + Uri.encode(nextCursor))
                    .header("Accept", "text/html")
                    .header("User-Agent", WEB_UA);
            if (cookies != null && cookies.length() > 0) nb.header("Cookie", cookies);
            String moreHtml;
            try {
                Response moreResp = webClient().newCall(nb.build()).execute();
                if (moreResp.code() != 200) {
                    Log.d(TAG, "more page HTTP " + moreResp.code());
                    moreResp.close();
                    break;
                }
                applyCookies(moreResp);
                ResponseBody rb = moreResp.body();
                moreHtml = rb != null ? rb.string() : "";
                hasNext = moreHtml.contains("interest-home-feed?after=");
                moreResp.close();
            } catch (IOException e) {
                Log.d(TAG, "more page failed: " + e);
                break;
            }
            String fresh = webCookies();   // tracker rotated mid-loop; keep the jar current
            if (fresh != null && fresh.length() > 0) cookies = fresh;
            List<String> moreIds = parseIds(moreHtml);
            int added = 0;
            for (String id : moreIds) {
                if (!ids.contains(id)) { ids.add(id); added++; }
            }
            Log.d(TAG, "more page " + (pages + 1) + ": " + moreIds.size() + " posts, " + added + " new"
                    + " top=" + String.join(",", moreIds.subList(0, Math.min(4, moreIds.size()))));
            if (added == 0) break;   // cursor exhausted or looping; stop
            pages++;
        }

        // Reddit pins the 3-post warm-up block identically on every refresh
        // (verified on-device: same three ids pull after pull) while page 2
        // rotates freely. Move the pinned block to the bottom of the page —
        // still shown, but the first screen changes on every pull, like the
        // web's refresh. The cursor must stay on the real paginated section.
        int cursorEnd = ids.size();
        if (pages >= 2 && ids.size() > warmCount) {
            java.util.List<String> warm =
                    new java.util.ArrayList<>(ids.subList(0, warmCount));
            java.util.List<String> rotated =
                    new java.util.ArrayList<>(ids.subList(warmCount, ids.size()));
            rotated.addAll(warm);
            ids = rotated;
            cursorEnd = ids.size() - warm.size();
        }
        if (ids.size() > 100) ids = ids.subList(0, 100);

        // 2. Full post data: one /api/info call (Apollo's hydration step).
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) joined.append(',');
            joined.append(ids.get(i));
        }
        // .json suffix is load-bearing: the extensionless /api/info serves
        // an HTML app shell to browser-UA clients even with Accept: json.
        String infoUrl = "https://" + host + "/api/info.json"
                + "?limit=" + ids.size()
                + "&raw_json=1"
                + "&always_show_media=1"
                + "&id=" + Uri.encode(joined.toString());
        // Hydrate with the same web session that produced the ids: info.json
        // answers the cookie session with a full Listing, while JRAW's
        // bearer — anonymous in a fork that never runs its OAuth login —
        // is 403'd for these ids.
        Request.Builder infoBuilder = new Request.Builder()
                .url(infoUrl)
                .header("Accept", "application/json")
                .header("User-Agent", WEB_UA);
        if (cookies != null && cookies.length() > 0) {
            infoBuilder.header("Cookie", cookies);
        }
        Response infoResp;
        try {
            infoResp = webClient().newCall(infoBuilder.build()).execute();
        } catch (IOException e) {
            // Failing the whole feed for a blip on our extra hop would show
            // an error where the native feed would have rendered.
            Log.d(TAG, "native: info fetch failed: " + e);
            return chain.proceed(req);
        }
        Log.d(TAG, "info HTTP " + infoResp.code() + " for " + ids.size() + " ids");
        if (infoResp.code() != 200) {
            hold(infoResp);
            infoResp.close();
            return chain.proceed(req);
        }
        ResponseBody ib = infoResp.body();
        String infoBody = ib != null ? ib.string() : "";
        String contentType = infoResp.headers().get("Content-Type");
        applyCookies(infoResp);
        infoResp.close();

        String listing;
        try {
            listing = buildListing(infoBody, ids, hasNext, cursorEnd);
        } catch (JSONException e) {
            Log.d(TAG, "info body not JSON: " + e);
            listing = null;
        }
        if (listing == null) {
            Log.d(TAG, "native: listing build failed (cooldown 5min)");
            holdUntil = now + 300000L;
            return chain.proceed(req);
        }

        // 3. Hand JRAW the swapped response. Content-Type stays
        // application/json (from the /api/info response), so RestResponse
        // parses it like any other listing.
        MediaType mt = MediaType.parse(contentType != null ? contentType : "application/json");
        if (mt == null) mt = MediaType.parse("application/json");
        Response swapped = infoResp.newBuilder()
                .request(req)
                .body(ResponseBody.create(mt, listing))
                .build();
        Log.d(TAG, "swapped: " + listing.length() + " bytes of listing JSON");
        return swapped;
    }

    // Post fullnames in document order, de-duplicated, ads and promoted
    // posts skipped (Apollo's ApolloForYouFeedParsePostIDs).
    static List<String> parseIds(String html) {
        List<String> ids = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Matcher tags = POST_TAG.matcher(html);
        while (tags.find()) {
            String attrs = tags.group(1);
            if (PROMOTED.matcher(attrs).find()) continue;
            Matcher m = POST_ID.matcher(attrs);
            if (!m.find()) continue;
            String fullname = m.group(1);
            if (seen.add(fullname)) ids.add(fullname);
        }
        return ids;
    }

    // The /api/info listing reordered to the fragment's order, hiding and
    // missing posts dropped, wrapped as a Listing JRAW can parse (Apollo's
    // ApolloForYouFeedOrderedChildren + ApolloForYouFeedListing).
    static String buildListing(String infoBody, List<String> ids, boolean hasNext,
            int cursorEnd) throws JSONException {
        JSONObject root = new JSONObject(infoBody);
        JSONObject data = root.optJSONObject("data");
        if (data == null) return null;
        JSONArray children = data.optJSONArray("children");
        if (children == null) return null;
        Map<String, JSONObject> byName = new HashMap<>();
        for (int i = 0; i < children.length(); i++) {
            JSONObject child = children.optJSONObject(i);
            if (child == null || !"t3".equals(child.optString("kind"))) continue;
            JSONObject d = child.optJSONObject("data");
            if (d == null) continue;
            // A post hidden on Reddit stays hidden here too.
            if (d.optBoolean("hidden", false)) continue;
            String name = d.optString("name", "");
            if (name.length() == 0) continue;
            byName.put(name, child);
        }
        Set<String> filters = filterPatterns();
        JSONArray out = new JSONArray();
        String last = null;
        for (int idx = 0; idx < ids.size(); idx++) {
            String id = ids.get(idx);
            JSONObject child = byName.get(id);
            if (child == null) continue;
            // The cursor tracks every post the fragment returned, muted or
            // not, so a fully-muted page still knows where to resume — and
            // stops at cursorEnd: the warm-up block moved to the bottom is
            // not part of the server's paging order.
            if (idx < cursorEnd) last = id;
            JSONObject d = child.optJSONObject("data");
            if (d != null && excluded(d.optString("subreddit", ""), filters)) continue;
            out.put(child);
        }
        android.util.Log.d(TAG, "buildListing: children=" + children.length()
                + " mapped=" + byName.size() + " kept=" + out.length()
                + " filters=" + filters.size() + " last=" + last);
        // Nothing hydratable at all means the fragment and /api/info disagree;
        // a page that is merely all-muted is a real answer with nothing in it.
        if (last == null) return null;
        JSONObject newData = new JSONObject();
        newData.put("after", hasNext ? ("fy_" + last) : JSONObject.NULL);
        newData.put("before", JSONObject.NULL);
        newData.put("children", out);
        newData.put("dist", out.length());
        JSONObject listing = new JSONObject();
        listing.put("kind", "Listing");
        listing.put("data", newData);
        return listing.toString();
    }

    // Boost's mute list: the pref_filter_subreddit string-set written by
    // Settings -> content filters, the same one ui/fragments/n consults when
    // a native feed appends posts. Entries are bare subreddit names, with
    // optional leading/trailing '*' wildcards.
    static Set<String> filterPatterns() {
        try {
            Context ctx = MyApplication.c;
            if (ctx == null) return java.util.Collections.emptySet();
            SharedPreferences sp = ctx.getSharedPreferences(
                    ctx.getPackageName() + "_preferences", Context.MODE_PRIVATE);
            Set<String> set = sp.getStringSet("pref_filter_subreddit", null);
            return set != null ? set : java.util.Collections.<String>emptySet();
        } catch (Throwable t) {
            return java.util.Collections.emptySet();
        }
    }

    // Matching mirrors ui/fragments/n's subreddit-filter rules, case-insensitively:
    // exact name, or prefix/suffix/substring via a leading, trailing or
    // surrounding '*'.
    static boolean excluded(String subreddit, Set<String> patterns) {
        if (subreddit.length() == 0 || patterns.isEmpty()) return false;
        String sub = subreddit.toLowerCase(java.util.Locale.US);
        for (String raw : patterns) {
            if (raw == null) continue;
            String p = raw.trim().toLowerCase(java.util.Locale.US);
            if (p.length() == 0) continue;
            if (p.length() > 1 && p.charAt(0) == '*' && p.charAt(p.length() - 1) == '*') {
                String inner = p.replace("*", "");
                if (inner.length() == 0 || sub.contains(inner)) return true;
            } else if (p.charAt(0) == '*') {
                if (sub.endsWith(p.substring(1))) return true;
            } else if (p.charAt(p.length() - 1) == '*') {
                if (sub.startsWith(p.substring(0, p.length() - 1))) return true;
            } else if (sub.equals(p)) {
                return true;
            }
        }
        return false;
    }

    static String base64Standard(String fullname) {
        try {
            return Base64.encodeToString(fullname.getBytes("UTF-8"), Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean enabled() {
        try {
            Context ctx = MyApplication.c;
            if (ctx == null) return true;
            // PreferenceManager's default file name is "<applicationId>_preferences";
            // derive it so the kill switch works under any package name.
            SharedPreferences sp = ctx.getSharedPreferences(
                    ctx.getPackageName() + "_preferences", Context.MODE_PRIVATE);
            return sp.getBoolean(PREF_KEY, true);
        } catch (Throwable t) {
            return true;
        }
    }

    // CookieManager.getCookie is per-URL, and Android's WebView can park
    // session cookies host-only on whatever origin the login flow used.
    // Apollo reads its whole cookie store (all domains) at harvest time; the
    // closest Android equivalent is probing the reddit surfaces the login
    // flow can touch and merging the union, so no domain is missed.
    private static final String[] COOKIE_PROBE_URLS = {
            "https://www.reddit.com",
            "https://accounts.reddit.com",
            "https://id.reddit.com",
            "https://reddit.com",
            "https://old.reddit.com",
    };

    // Feed snapshots are keyed to the session_tracker/edgebucket cookies;
    // reddit rotates them per response. The browser jar advances them on
    // every web page load — our client must write the rotated values back,
    // or every refresh replays the same snapshot (same stories, forever).
    static void applyCookies(okhttp3.Response resp) {
        try {
            java.util.List<String> setCookies = resp.headers("Set-Cookie");
            if (setCookies == null || setCookies.isEmpty()) return;
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            for (String c : setCookies) {
                if (c == null || c.indexOf('=') < 0) continue;
                cm.setCookie("https://www.reddit.com", c);
            }
            cm.flush();
        } catch (Throwable ignored) { /* best effort; next request still works */ }
    }

    static String cookieNames() {
        try {
            String all = android.webkit.CookieManager.getInstance()
                    .getCookie("https://www.reddit.com");
            if (all == null) return "none";
            StringBuilder sb = new StringBuilder();
            for (String pair : all.split(";")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(pair.trim(), 0, eq).append('(').append(pair.trim().length() - eq - 1).append(')');
            }
            return sb.toString();
        } catch (Throwable t) { return "?"; }
    }

    static String webCookies() {
        StringBuilder merged = new StringBuilder();
        java.util.Set<String> seen = new java.util.HashSet<>();
        try {
            CookieManager cm = CookieManager.getInstance();
            for (String url : COOKIE_PROBE_URLS) {
                String c = cm.getCookie(url);
                if (c == null) continue;
                for (String part : c.split(";")) {
                    String p = part.trim();
                    int eq = p.indexOf('=');
                    if (eq <= 0) continue;
                    String name = p.substring(0, eq);
                    if (seen.add(name)) {
                        if (merged.length() > 0) merged.append("; ");
                        merged.append(p);
                    }
                }
            }
        } catch (Throwable t) {
            // CookieManager must be created on the main process; the feed can
            // also load in a worker process. Fall through to the stored copy.
        }
        // Don't require a specific cookie name: reddit has changed session
        // cookie names before. Apollo persists whatever header the fragment
        // endpoint itself accepted; send what the jar has and let the
        // fragment's logged-in marker be the judge.
        if (merged.length() > 0) return merged.toString();
        String saved = storedCookie();
        if (saved != null && saved.length() > 0) {
            Log.d(TAG, "using stored web session cookies");
            return saved;
        }
        return null;
    }

    // Names only — lets logcat show which session cookies exist without
    // dumping a live session's values into the system log.
    static String cookieNames(String cookieHeader) {
        StringBuilder sb = new StringBuilder("[");
        for (String part : cookieHeader.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                if (sb.length() > 1) sb.append(' ');
                sb.append(part.substring(0, eq).trim());
            }
        }
        return sb.append(']').toString();
    }

    static String storedCookie() {
        try {
            Context ctx = MyApplication.c;
            if (ctx == null) return null;
            return ctx.getSharedPreferences(
                    ctx.getPackageName() + "_preferences", Context.MODE_PRIVATE)
                    .getString(PREF_COOKIE, null);
        } catch (Throwable t) {
            return null;
        }
    }

    static void rememberCookie(String cookie) {
        try {
            Context ctx = MyApplication.c;
            if (ctx == null) return;
            ctx.getSharedPreferences(
                    ctx.getPackageName() + "_preferences", Context.MODE_PRIVATE)
                    .edit().putString(PREF_COOKIE, cookie).apply();
        } catch (Throwable t) {
            // Losing the cache is fine; the live jar still works next time.
        }
    }

    // Pointed at the standalone accounts.reddit.com login form. The jar's
    // cookies (reddit_session/token_v2) come from Boost's legacy i.reddit.com
    // OAuth WebView and the /login/ page just confirms them (a "continue"
    // interstitial) without issuing anything; the accounts form is the flow
    // that mints web_session, which is what the fragment endpoint needs.
    static void promptWebLogin(String failedCookies) {
        if (promptedWebLogin) return;
        promptedWebLogin = true;
        promptBaseline = failedCookies;
        try {
            Context ctx = MyApplication.c;
            if (ctx == null) return;
            // The legacy i.reddit.com cookies (reddit_session/token_v2) make
            // every reddit login page — www /login/ and accounts alike — show
            // a signed-in screen instead of the form, and only the form mints
            // web_session. Clear the jar so the sheet shows the form; Boost's
            // own API auth is an OAuth bearer and needs none of these cookies.
            try {
                CookieManager.getInstance().removeAllCookies(null);
                CookieManager.getInstance().removeAllCookie();
                Log.d(TAG, "cleared webview cookies (stuck legacy session state)");
            } catch (Throwable t) {
                Log.d(TAG, "cookie clear failed: " + t);
            }
            Intent intent = new Intent(ctx, com.rubenmayayo.reddit.ui.activities.WebViewActivity.class);
            intent.putExtra("url", "https://accounts.reddit.com/login");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            Log.d(TAG, "opened in-app browser for reddit.com web sign-in");
        } catch (Throwable t) {
            Log.d(TAG, "could not open web sign-in: " + t);
        }
    }

    static void hold(Response resp) {
        long ms = 300000L;
        try {
            Headers h = resp.headers();
            String reset = h != null ? h.get("x-ratelimit-reset") : null;
            if (reset != null) {
                ms = Long.parseLong(reset.trim()) * 1000L;
                if (ms > 900000L) ms = 900000L;
            }
        } catch (Throwable t) {
            ms = 300000L;
        }
        holdUntil = System.currentTimeMillis() + ms;
    }
}
