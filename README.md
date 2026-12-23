# Boost "For You" hot feed (parallel web-session architecture)

STATUS Dec 23: WORKING. Home's Hot feed serves reddit's personalized For You via the web
session (fragment ids -> oauth/api/info.json hydration -> JRAW-shaped listing swap),
verified on-device: paging (`after=fy_*`), filters (48 patterns), no crash.
Current apk: boost-foryou-1.14.5-parallel.apk sha256 7fec63c891c7ff6bc93bb57f07552f01463d1af4432c5ec8b5b38eeba5ffa85d
(= git tag working-7fec63c8; `./build.sh` regenerates it byte-for-byte from foryou-source/ + the checked-in base)

Architecture (Apollo-faithful): WebView cookie jar holds a real reddit web session
(reddit_session JWT, amr:["pwd"] — sheet-based login only when jar is stale). Both feed
calls go through a STANDALONE okhttp3.OkHttpClient (webClient()) with explicit
Cookie+browser-UA headers: JRAW's interceptors rewrite headers and its anonymous OAuth
bearer gets 403'd. Fragment (svc/shreddit/feeds/interest-home-feed?feed=for-you&render-mode=
partial) requires logged-in marker ` user-logged-in ` (Apollo's check; still valid).
Hydration MUST be /api/info.json (the extensionless /api/info serves an HTML app shell to
browser-UA clients). Only /hot is intercepted; Best/Rising/etc are native escape hatches.

Five stacked failures fixed to get here (each visible only after the previous fix):
1. JRAW bearer NPE on header(Cookie,null); 2. JRAW interceptor rewriting the fragment
request; 3. oauth 403 for anonymous bearer (cookie session fixes it — info.json accepts
cookie-only auth); 4. /api/info without .json -> HTML shell; 5. compile-only stub
JSONArray.put(JSONObject) doesn't exist on platform org.json (must bind put(Object)).

## patcheddit/Morphe coexistence build (option 2, Dec 23)

boost-foryou-1.14.5-morphe.apk (sha256 91612e4884d7736f658591d1c9ccd091ee6e5cb87d5e72b10296f40f71ab6efb) — same ForYou app PLUS 44 patcheddit fixes (bundle 2.7.0,
Morphe desktop CLI 2.8.0), lives beside store Boost as .foryou. Rebuild: ./patcheddit-pipeline.sh
(inputs: patcheddit-bundle-2.7.0.mpp here; morphe-desktop-2.8.0-all.jar from
github.com/MorpheApp/morphe-desktop releases -> /tmp/morphe-desktop-all.jar).
The renamed-package tradeoff is neutralized by step 4 of the pipeline: five hard-coded
stock-package constants in classes4.dex (the Morphe extension dex) are rewritten to .foryou
via the vendored smali toolchain (tools/, plus antlr-runtime+ST4 for the assembler) —
without that, the Patcheddit menu is an info sheet with no switches and resource lookups
no-op. Verified on-device: switches render, ForYou intact. NEVER apply that literal rewrite
to the app's own dexes (string pool doubles as class descriptors). Manifest-rename rules (each = one crash) are in the script.
Verified: boots clean, provider/model-scan/Firebase all OK; first run needs onboarding + login
(coexisting app keeps its own WebView cookie jar — wiped in testing).
To revert any time: ./build.sh && adb install -r (or git checkout working-7fec63c8).

Debug logging stays in the build under tag BoostForyou (`adb logcat -s BoostForyou`);
`session probe:` logs a privacy-safe fingerprint of the session cookie (prefix+length).

## Install

    adb install boost-foryou-1.14.5-parallel.apk

No uninstall needed. It starts empty: enter your Reddit client ID, log in,
re-add your content filters (Settings → content filters — the clone shares
nothing with stock Boost, and For You filtering reads that list), and point
widgets/notification access at the new copy if you use them.

## Diagnosis state (Dec 23, afternoon)

Proven by direct experiment (replaying the Mac's logged-in reddit session with curl):
the fragment endpoint accepts a modern `reddit_session` JWT (`amr:["pwd"]`, eyJ…) from ANY
client/UA — marker present even with okhttp-style requests. Orion shows ` user-logged-in `
logged-in. So marker rule + endpoint are fine. The phone's jar evidently carries a
`reddit_session` reddit does not treat as a web session (scope/issuer differ), and
JRAW's interceptors may also rewrite the fragment request. This build: (a) sends the
fragment request through a fresh OkHttpClient with exactly our headers, (b) logs
`session probe: reddit_session=eyJ... len=N` so the next log distinguishes
JWT-shaped-but-rejected from stale/legacy value. If the probe shows a non-JWT value or a
JWT that is still rejected, the remaining fix is to harvest the full web-login session the
way Apollo does (native OAuth flow yielding a pwd-scope cookie) or replace the session
check with personalization signals.

## How it works

Reddit's For You feed has no Data API endpoint, only server-rendered HTML on
the website. The patch adds one okhttp Interceptor to JRAW's client
(OkHttpAdapter). Home lists are fetched from `https://oauth.reddit.com/<sort>`
— a path no other listing uses — and only the `/hot` request is swapped. So
the sort spinner is the switch: **Hot = For You** (Hot is Boost's Home
default); pick Best, New, Rising etc. for the native front page. When Home
loads on Hot:

1. `GET https://www.reddit.com/svc/shreddit/feeds/interest-home-feed?feed=for-you&render-mode=partial`
   with the app's reddit.com web cookies.
2. The ordered `<shreddit-post id="t3_...">` ids are extracted (ads and
   promoted posts skipped).
3. One `/api/info?id=...` call hydrates them into real posts, reordered to
   the For You order; hidden posts dropped, and posts from subreddits you
   muted under Settings → content filters excluded (Reddit mutes most feeds
   server-side but For You leaks muted subs through, so the patch filters
   them feed-level, like Apollo does).
4. JRAW gets a normal Listing JSON back and renders it like any Home feed.
   Pages continue with a `fy_<id>` cursor.

The ranking is entirely Reddit's server-side algorithm; nothing is
reimplemented client-side.

## Does it engage on your device? (web session)

The fragment personalizes only with a logged-in reddit.com **web session**.
Boost's feed request can't see Chrome's cookies, and a restored backup
brings the OAuth token but no web session. So this build does what Apollo
does (its `ApolloWebSessionStore`): the first time Home on Hot finds no
session, the WebView cookie jar is cleared and reddit.com's standalone login form (accounts.reddit.com) opens in Boost's in-app browser — log in there
normally, close it, and pull-to-refresh Home (15s cooldown). A working
session's cookie header is stored (`foryou_web_cookie` in the app's
preferences), so later launches work without re-opening the browser.

If you skip or dismiss the browser, you can open it yourself. (Plain
reddit.com is not enough: Boost's OAuth login WebView goes through the
legacy i.reddit.com flow and only ever gets legacy cookies —
reddit_session/token_v2 — while the For You endpoint needs web_session.
Those legacy cookies make every login page show a "signed in, continue?"
interstitial instead of the form, and only the form mints web_session —
which is why the prompt clears the jar before opening the sheet.):

    adb shell am start -n com.rubenmayayo.reddit.foryou/com.rubenmayayo.reddit.ui.activities.WebViewActivity --es url "https://accounts.reddit.com/login"

Without a session the patch silently keeps the native feed — Home on Hot
looks like plain Hot. With one it swaps; the log tag `BoostForyou` (see
Diagnostics) says which happened.

## Kill switch

For You is on by default with no in-app toggle. Without root the switch is
a build: `adb install -r boost-foryou-1.14.5-offtest.apk` installs a variant
whose interceptor always no-ops (`offtest` in its filename); reinstall
`boost-foryou-1.14.5-parallel.apk` to turn For You back on. With root, the
pref `foryou_enabled=false` in the app's shared_prefs works too.

Any failure (429, expired session, endpoint drift) also reverts to the native
feed automatically, with a cooldown, so the patch is fail-safe by design.

## Known differences from stock

- "Open with" prompts for reddit.com links now also offer Boost For You
  (it registers the same web intent filters); pick whichever you want, or
  disable the clone's link handling in system app settings.
- Donations via Google Play billing won't complete: purchases can't verify
  against the clone's package/signature.
- The in-app "new version available" prompt downloads the stock APK, which
  can't update this clone (different signature). Just dismiss it; re-patch
  when a release is worth taking.
- Analytics/FCM for the clone's package may be rejected by Google's API key
  restrictions; expect silent no-ops, not crashes.
- If a For You post crashes the media viewer (CancellationException) or its
  comments open to "nothing here": most likely that post lives in a muted,
  private or restricted subreddit — the API can't fetch its comments/media
  without sub access, and the For You feed only shows it because Reddit
  recommends it. Opening the same post in stock Boost should fail the same
  way; if it doesn't, share the post link and report it.

## Provenance

- Built 2026-12-23 from the official `boost-for-reddit-1.14.5.apk`
  (official sha256 `f17a7dcba8922818f93dcfc6d729377f44cb7dc557258d54f7442c46796d4ddb`).
- This APK's sha256: `4920d87f4347f8bd1e98b03d6de373f2cf59a368bbebfdb900b2d0b5461b1063`
  (2026-12-23 rebuild: feed-level subreddit-filter exclusion, cursor advances
  past muted posts, For You gated to the Hot sort so other sorts stay native,
  and an I/O blip on the hydration hop now falls back to native instead of
  showing a feed error). Supersedes the same-day earlier builds: all prior
  builds carried a NullPointerException on the fragment request
  (header(\"Authorization\", null) is rejected by this okhttp version; the
  documented call is removeHeader()), so For You never engaged on-device —
  what looked like For You was native Hot with Reddit's recommended posts.
- Changes vs. the official APK, all auditable:
  1. Manifest: package rename, six provider authorities renamed, one
     signature permission renamed, three settings/shortcut target packages,
     label text. No components added.
  2. `classes.dex`: five instructions in `OkHttpAdapter.newOkHttpClient()`
     (install the interceptor), and removal of the never-called JRAW method
     `getProxy()` — required because the dex sits exactly at the 65536
     method-id ceiling.
  3. `classes3.dex`: new, contains only
     `com.rubenmayayo.reddit.foryou.ForYouInterceptor` (source in
     `foryou-source/`, rebuild: javac `--release 8` against API stubs + D8
     `--min-api 21`, then uber-apk-signer 1.3.0 sign/verify).
- Re-signed with `foryou.keystore` (pass `android`, alias `boostforyou`);
  same key as any future re-patch so you can update the clone over itself.

## Diagnostics

The interceptor logs one line per decision under the tag `BoostForyou`
(release build includes it on purpose). To capture what Home load is doing:

    adb logcat -c
    # open the app, reproduce
    adb logcat -d -s BoostForyou > ~/boost-foryou.log

A healthy For You load looks like: `home /hot request` -> `fragment ok:
ids=N` -> `info HTTP 200` -> `buildListing: kept=N` -> `swapped: ... bytes`.
Anything ending in `native: <reason>` explains the fallback to plain Hot.## Toolchain (updated Dec 23 — old ~/Library/Android/sdk path is gone)

Homebrew on this Mac, everything working as of this session:
- `JAVA_HOME=/opt/homebrew/opt/openjdk` (JDK 27; `java` without JAVA_HOME fails — system stub has no JVM)
- SDK root: `/opt/homebrew/share/android-commandlinetools` (brew `android-commandlinetools`)
- Installed via `sdkmanager --sdk_root=$ANDROID_HOME "build-tools;35.0.0" "platforms;android-34"` (dl.google.com works now)
- `adb` = /opt/homebrew/bin/adb (brew android-platform-tools), device RFGL71AEYJV
- build-tools 35 `dexdump strings` is picky; verify dex strings with `python3 zipfile` on the apk instead
- javac 27: use `-source 8 -target 8 -bootclasspath $ANDROID_HOME/platforms/android-34/android.jar` (no --release)
- d8: `$ANDROID_HOME/build-tools/35.0.0/d8 --release --min-api 21 --lib <android.jar> --output <dir> <classes>`
- Sign: `apksigner sign --ks /tmp/boost-fork/foryou.keystore --ks-pass pass:android --ks-key-alias boostforyou`
  (cert SHA256 C1:BB:4D:1B:… — matches all installed builds; required for -r reinstall)
- Build loop: compile src-foryou → d8 → rename classes.dex→classes3.dex → `zip <apk-copy> classes3.dex` → sign → `adb install -r`.
  ALWAYS assert `ForYouInterceptor.class` exists after javac before assembling — a partial javac output once shipped a
  dex missing the interceptor while every downstream check passed.
- src-foryou carries minimal stubs (okhttp3 Request/Response/Call/OkHttpClient/HttpUrl/Interceptor, android.util.Log,
  android.content.SharedPreferences, android.webkit.*, org.json) — compile-only; real implementations come from the app.

## Install

    adb install boost-foryou-1.14.5-parallel.apk

No uninstall needed. It starts empty: enter your Reddit client ID, log in,
re-add your content filters (Settings → content filters — the clone shares
nothing with stock Boost, and For You filtering reads that list), and point
widgets/notification access at the new copy if you use them.

## Diagnosis state (Dec 23, afternoon)

Proven by direct experiment (replaying the Mac's logged-in reddit session with curl):
the fragment endpoint accepts a modern `reddit_session` JWT (`amr:["pwd"]`, eyJ…) from ANY
client/UA — marker present even with okhttp-style requests. Orion shows ` user-logged-in `
logged-in. So marker rule + endpoint are fine. The phone's jar evidently carries a
`reddit_session` reddit does not treat as a web session (scope/issuer differ), and
JRAW's interceptors may also rewrite the fragment request. This build: (a) sends the
fragment request through a fresh OkHttpClient with exactly our headers, (b) logs
`session probe: reddit_session=eyJ... len=N` so the next log distinguishes
JWT-shaped-but-rejected from stale/legacy value. If the probe shows a non-JWT value or a
JWT that is still rejected, the remaining fix is to harvest the full web-login session the
way Apollo does (native OAuth flow yielding a pwd-scope cookie) or replace the session
check with personalization signals.

## How it works

Reddit's For You feed has no Data API endpoint, only server-rendered HTML on
the website. The patch adds one okhttp Interceptor to JRAW's client
(OkHttpAdapter). Home lists are fetched from `https://oauth.reddit.com/<sort>`
— a path no other listing uses — and only the `/hot` request is swapped. So
the sort spinner is the switch: **Hot = For You** (Hot is Boost's Home
default); pick Best, New, Rising etc. for the native front page. When Home
loads on Hot:

1. `GET https://www.reddit.com/svc/shreddit/feeds/interest-home-feed?feed=for-you&render-mode=partial`
   with the app's reddit.com web cookies.
2. The ordered `<shreddit-post id="t3_...">` ids are extracted (ads and
   promoted posts skipped).
3. One `/api/info?id=...` call hydrates them into real posts, reordered to
   the For You order; hidden posts dropped, and posts from subreddits you
   muted under Settings → content filters excluded (Reddit mutes most feeds
   server-side but For You leaks muted subs through, so the patch filters
   them feed-level, like Apollo does).
4. JRAW gets a normal Listing JSON back and renders it like any Home feed.
   Pages continue with a `fy_<id>` cursor.

The ranking is entirely Reddit's server-side algorithm; nothing is
reimplemented client-side.

## Does it engage on your device? (web session)

The fragment personalizes only with a logged-in reddit.com **web session**.
Boost's feed request can't see Chrome's cookies, and a restored backup
brings the OAuth token but no web session. So this build does what Apollo
does (its `ApolloWebSessionStore`): the first time Home on Hot finds no
session, the WebView cookie jar is cleared and reddit.com's standalone login form (accounts.reddit.com) opens in Boost's in-app browser — log in there
normally, close it, and pull-to-refresh Home (15s cooldown). A working
session's cookie header is stored (`foryou_web_cookie` in the app's
preferences), so later launches work without re-opening the browser.

If you skip or dismiss the browser, you can open it yourself. (Plain
reddit.com is not enough: Boost's OAuth login WebView goes through the
legacy i.reddit.com flow and only ever gets legacy cookies —
reddit_session/token_v2 — while the For You endpoint needs web_session.
Those legacy cookies make every login page show a "signed in, continue?"
interstitial instead of the form, and only the form mints web_session —
which is why the prompt clears the jar before opening the sheet.):

    adb shell am start -n com.rubenmayayo.reddit.foryou/com.rubenmayayo.reddit.ui.activities.WebViewActivity --es url "https://accounts.reddit.com/login"

Without a session the patch silently keeps the native feed — Home on Hot
looks like plain Hot. With one it swaps; the log tag `BoostForyou` (see
Diagnostics) says which happened.

## Kill switch

For You is on by default with no in-app toggle. Without root the switch is
a build: `adb install -r boost-foryou-1.14.5-offtest.apk` installs a variant
whose interceptor always no-ops (`offtest` in its filename); reinstall
`boost-foryou-1.14.5-parallel.apk` to turn For You back on. With root, the
pref `foryou_enabled=false` in the app's shared_prefs works too.

Any failure (429, expired session, endpoint drift) also reverts to the native
feed automatically, with a cooldown, so the patch is fail-safe by design.

## Known differences from stock

- "Open with" prompts for reddit.com links now also offer Boost For You
  (it registers the same web intent filters); pick whichever you want, or
  disable the clone's link handling in system app settings.
- Donations via Google Play billing won't complete: purchases can't verify
  against the clone's package/signature.
- The in-app "new version available" prompt downloads the stock APK, which
  can't update this clone (different signature). Just dismiss it; re-patch
  when a release is worth taking.
- Analytics/FCM for the clone's package may be rejected by Google's API key
  restrictions; expect silent no-ops, not crashes.
- If a For You post crashes the media viewer (CancellationException) or its
  comments open to "nothing here": most likely that post lives in a muted,
  private or restricted subreddit — the API can't fetch its comments/media
  without sub access, and the For You feed only shows it because Reddit
  recommends it. Opening the same post in stock Boost should fail the same
  way; if it doesn't, share the post link and report it.

## Provenance

- Built 2026-12-23 from the official `boost-for-reddit-1.14.5.apk`
  (official sha256 `f17a7dcba8922818f93dcfc6d729377f44cb7dc557258d54f7442c46796d4ddb`).
- This APK's sha256: `4920d87f4347f8bd1e98b03d6de373f2cf59a368bbebfdb900b2d0b5461b1063`
  (2026-12-23 rebuild: feed-level subreddit-filter exclusion, cursor advances
  past muted posts, For You gated to the Hot sort so other sorts stay native,
  and an I/O blip on the hydration hop now falls back to native instead of
  showing a feed error). Supersedes the same-day earlier builds: all prior
  builds carried a NullPointerException on the fragment request
  (header(\"Authorization\", null) is rejected by this okhttp version; the
  documented call is removeHeader()), so For You never engaged on-device —
  what looked like For You was native Hot with Reddit's recommended posts.
- Changes vs. the official APK, all auditable:
  1. Manifest: package rename, six provider authorities renamed, one
     signature permission renamed, three settings/shortcut target packages,
     label text. No components added.
  2. `classes.dex`: five instructions in `OkHttpAdapter.newOkHttpClient()`
     (install the interceptor), and removal of the never-called JRAW method
     `getProxy()` — required because the dex sits exactly at the 65536
     method-id ceiling.
  3. `classes3.dex`: new, contains only
     `com.rubenmayayo.reddit.foryou.ForYouInterceptor` (source in
     `foryou-source/`, rebuild: javac `--release 8` against API stubs + D8
     `--min-api 21`, then uber-apk-signer 1.3.0 sign/verify).
- Re-signed with `foryou.keystore` (pass `android`, alias `boostforyou`);
  same key as any future re-patch so you can update the clone over itself.

## Diagnostics

The interceptor logs one line per decision under the tag `BoostForyou`
(release build includes it on purpose). To capture what Home load is doing:

    adb logcat -c
    # open the app, reproduce
    adb logcat -d -s BoostForyou > ~/boost-foryou.log

A healthy For You load looks like: `home /hot request` -> `fragment ok:
ids=N` -> `info HTTP 200` -> `buildListing: kept=N` -> `swapped: ... bytes`.
Anything ending in `native: <reason>` explains the fallback to plain Hot.
