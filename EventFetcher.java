import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.*;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class EventFetcher {
    private static final String DB_URL = "jdbc:sqlite:events.db";
    private static final String HTML_FILE = "index.html";
    private static final String API_HOST = "twitter241.p.rapidapi.com";

    public static void main(String[] args) {
        String apiKey = System.getenv("RAPIDAPI_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("エラー: 環境変数 RAPIDAPI_KEY が設定されていません。");
            System.exit(1);
        }

        // 引数または環境変数 TARGET_ID から対象IDを取得（未指定時は gutituvo）
        String rawId = (args.length > 0 && !args[0].isBlank())
                ? args[0]
                : System.getenv().getOrDefault("TARGET_ID", "gutituvo");
        String accountId = normalizeAccountId(rawId);

        int daysBack = 62; // 直近2ヶ月分を対象

        try {
            initDatabase();
            System.out.println("取得開始: @" + accountId);
            List<String> lines = fetchTweetsFromApi(accountId, apiKey);
            int added = 0;
            for (String line : lines) {
                added += parseLineAndSave(line, "@" + accountId, daysBack);
            }
            exportHtmlReport();
            System.out.println("完了: " + lines.size() + " 件取得し、新規 " + added + " 件を保存・HTML出力しました。");
        } catch (Exception e) {
            System.err.println("実行エラー: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static void initDatabase() throws SQLException {
        try (Connection conn = DriverManager.getConnection(DB_URL);
             Statement stmt = conn.createStatement()) {
            String sql = "CREATE TABLE IF NOT EXISTS events (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "account_id TEXT NOT NULL," +
                    "full_date TEXT NOT NULL," +
                    "display_date TEXT NOT NULL," +
                    "event_time TEXT NOT NULL," +
                    "category TEXT NOT NULL," +
                    "content TEXT NOT NULL," +
                    "UNIQUE(account_id, full_date, content)" +
                    ");";
            stmt.execute(sql);
        }
    }

    private static List<String> fetchTweetsFromApi(String username, String apiKey) throws Exception {
        HttpClient client = HttpClient.newHttpClient();

        HttpRequest userReq = HttpRequest.newBuilder()
                .uri(URI.create("https://" + API_HOST + "/user?username=" + username))
                .header("x-rapidapi-key", apiKey)
                .header("x-rapidapi-host", API_HOST)
                .GET()
                .build();
        HttpResponse<String> userRes = client.send(userReq, HttpResponse.BodyHandlers.ofString());
        if (userRes.statusCode() != 200) {
            throw new RuntimeException("ユーザー情報取得失敗 HTTP " + userRes.statusCode() + ": " + userRes.body());
        }

        Matcher idMatcher = Pattern.compile("\"rest_id\"\\s*:\\s*\"(\\d+)\"").matcher(userRes.body());
        if (!idMatcher.find()) {
            throw new RuntimeException("指定されたIDの rest_id が見つかりませんでした。");
        }
        String restId = idMatcher.group(1);

        HttpRequest tweetsReq = HttpRequest.newBuilder()
                .uri(URI.create("https://" + API_HOST + "/user-tweets?user=" + restId + "&count=40"))
                .header("x-rapidapi-key", apiKey)
                .header("x-rapidapi-host", API_HOST)
                .GET()
                .build();
        HttpResponse<String> tweetsRes = client.send(tweetsReq, HttpResponse.BodyHandlers.ofString());
        if (tweetsRes.statusCode() != 200) {
            throw new RuntimeException("ポスト一覧取得失敗 HTTP " + tweetsRes.statusCode());
        }

        List<String> results = new ArrayList<>();
        String json = tweetsRes.body();
        Matcher blockMatcher = Pattern.compile("\"created_at\"\\s*:\\s*\"([^\"]+)\".*?\"full_text\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"").matcher(json);
        DateTimeFormatter xDateFmt = DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss Z yyyy", Locale.ENGLISH);

        while (blockMatcher.find()) {
            String rawDate = blockMatcher.group(1);
            String rawText = unescapeJsonString(blockMatcher.group(2)).replaceAll("\\s+", " ").trim();
            if (rawText.startsWith("RT @")) continue;
            String isoDate = LocalDate.now().toString();
            try {
                isoDate = ZonedDateTime.parse(rawDate, xDateFmt).toLocalDate().toString();
            } catch (Exception ignored) {}
            results.add(isoDate + " " + rawText);
        }
        return results;
    }

    private static String unescapeJsonString(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(++i);
                if (next == 'n' || next == 'r' || next == 't') sb.append(' ');
                else if (next == '"' || next == '\\' || next == '/') sb.append(next);
                else if (next == 'u' && i + 4 < s.length()) {
                    try {
                        sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                        i += 4;
                    } catch (Exception e) { sb.append(next); }
                } else sb.append(next);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String normalizeAccountId(String input) {
        if (input == null) return "";
        String s = input.trim().replaceAll("^https?://(www\\.)?(x\\.com|twitter\\.com)/", "");
        if (s.contains("/")) s = s.substring(0, s.indexOf('/'));
        if (s.contains("?")) s = s.substring(0, s.indexOf('?'));
        return s.replace("@", "").replaceAll("[^A-Za-z0-9_]", "");
    }

    private static int parseLineAndSave(String line, String accountId, int daysBack) {
        LocalDate postDate = LocalDate.now();
        String body = line;
        Matcher isoMatcher = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})\\s+(.*)$").matcher(line);
        if (isoMatcher.find()) {
            try {
                postDate = LocalDate.parse(isoMatcher.group(1));
                body = isoMatcher.group(2).trim();
            } catch (Exception ignored) {}
        }
        if (postDate.isBefore(LocalDate.now().minusDays(daysBack))) return 0;

        LocalDate eventDate = extractEventDate(body, postDate);
        String timeStr = extractEventTime(body);
        String category = classifyCategory(body);
        String fullDate = eventDate.format(DateTimeFormatter.ofPattern("yyyy/MM/dd"));
        String dow = eventDate.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.JAPANESE);
        String displayDate = fullDate + " (" + dow + ")";

        return insertEvent(accountId, fullDate, displayDate, timeStr, category, body) ? 1 : 0;
    }

    private static LocalDate extractEventDate(String text, LocalDate baseDate) {
        if (text.contains("明日")) return baseDate.plusDays(1);
        if (text.contains("明後日")) return baseDate.plusDays(2);
        Matcher m = Pattern.compile("(?:(\\d{4})[年/.-])?(\\d{1,2})[月/](\\d{1,2})日?").matcher(text);
        while (m.find()) {
            try {
                int month = Integer.parseInt(m.group(2));
                int day = Integer.parseInt(m.group(3));
                if (month >= 1 && month <= 12 && day >= 1 && day <= 31) {
                    int year = (m.group(1) != null) ? Integer.parseInt(m.group(1)) : baseDate.getYear();
                    LocalDate candidate = LocalDate.of(year, month, day);
                    if (m.group(1) == null && candidate.isBefore(baseDate.minusDays(14))) candidate = candidate.plusYears(1);
                    return candidate;
                }
            } catch (Exception ignored) {}
        }
        return baseDate;
    }

    private static String extractEventTime(String text) {
        Matcher m1 = Pattern.compile("(\\d{1,2})[:：](\\d{2})").matcher(text);
        if (m1.find()) {
            int h = Integer.parseInt(m1.group(1)), min = Integer.parseInt(m1.group(2));
            if (h <= 29 && min <= 59) return String.format("%02d:%02d", h, min);
        }
        Matcher m2 = Pattern.compile("(\\d{1,2})時(半)?").matcher(text);
        if (m2.find()) {
            int h = Integer.parseInt(m2.group(1));
            if (h <= 29) return String.format("%02d:%s", h, m2.group(2) != null ? "30" : "00");
        }
        return "時間未定";
    }

    private static String classifyCategory(String text) {
        String lower = text.toLowerCase();
        if (lower.matches(".*(グッズ|発売|予約|受注|booth|アクスタ|缶バッジ|ボイス|販売開始|新衣装記念|誕生日記念).*")) return "グッズ・発売";
        if (lower.matches(".*(配信|枠|歌枠|雑談|プレミア公開|youtube|twitch|生放送|メン限|shorts|動画投稿|プレミア).*")) return "配信・動画";
        if (lower.matches(".*(イベント|ライブ|出演|コラボ|大会|フェス|オフライン|企画).*")) return "イベント・告知";
        return "日常・その他";
    }

    private static boolean insertEvent(String accountId, String fullDate, String displayDate, String eventTime, String category, String content) {
        String sql = "INSERT OR IGNORE INTO events(account_id, full_date, display_date, event_time, category, content) VALUES(?,?,?,?,?,?)";
        try (Connection conn = DriverManager.getConnection(DB_URL);
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, accountId);
            pstmt.setString(2, fullDate);
            pstmt.setString(3, displayDate);
            pstmt.setString(4, eventTime);
            pstmt.setString(5, category);
            pstmt.setString(6, content);
            return pstmt.executeUpdate() > 0;
        } catch (SQLException e) {
            return false;
        }
    }

    private static void exportHtmlReport() throws Exception {
        List<String[]> rows = new ArrayList<>();
        String sql = "SELECT full_date, display_date, event_time, category, account_id, content FROM events ORDER BY full_date ASC, event_time ASC";
        try (Connection conn = DriverManager.getConnection(DB_URL);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(new String[]{
                        rs.getString("full_date"), rs.getString("display_date"), rs.getString("event_time"),
                        rs.getString("category"), rs.getString("account_id"), rs.getString("content")
                });
            }
        }

        StringBuilder jsonArray = new StringBuilder("[");
        for (int i = 0; i < rows.size(); i++) {
            String[] r = rows.get(i);
            if (i > 0) jsonArray.append(",");
            jsonArray.append("{\"fullDate\":\"").append(escapeJson(r[0])).append("\",")
                    .append("\"displayDate\":\"").append(escapeJson(r[1])).append("\",")
                    .append("\"time\":\"").append(escapeJson(r[2])).append("\",")
                    .append("\"category\":\"").append(escapeJson(r[3])).append("\",")
                    .append("\"account\":\"").append(escapeJson(r[4])).append("\",")
                    .append("\"content\":\"").append(escapeJson(r[5])).append("\"}");
        }
        jsonArray.append("]");

        String html = "<!DOCTYPE html>\n<html lang=\"ja\">\n<head>\n<meta charset=\"UTF-8\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n<title>X 配信・グッズ・イベントカレンダー</title>\n<style>\n" +
                ":root { --bg:#0f172a; --card:#1e293b; --text:#f8fafc; --muted:#94a3b8; --border:#334155; --stream:#38bdf8; --goods:#fb923c; --event:#c084fc; --other:#94a3b8; }\n" +
                "* { box-sizing:border-box; margin:0; padding:0; }\n" +
                "body { font-family:'Segoe UI','Meiryo',sans-serif; background:var(--bg); color:var(--text); padding:24px; line-height:1.6; }\n" +
                ".container { max-width:1180px; margin:0 auto; }\n" +
                "header { display:flex; flex-wrap:wrap; justify-content:space-between; align-items:center; gap:16px; margin-bottom:24px; padding-bottom:16px; border-bottom:1px solid var(--border); }\n" +
                "h1 { font-size:1.5rem; background:linear-gradient(90deg,#38bdf8,#c084fc); -webkit-background-clip:text; -webkit-text-fill-color:transparent; }\n" +
                ".controls { display:flex; flex-wrap:wrap; gap:10px; align-items:center; }\n" +
                ".tab-group,.view-toggle { display:flex; background:var(--card); padding:4px; border-radius:10px; border:1px solid var(--border); }\n" +
                ".tab-btn { background:transparent; border:none; color:var(--muted); padding:8px 14px; border-radius:7px; cursor:pointer; font-weight:bold; font-size:0.88rem; transition:0.2s; }\n" +
                ".tab-btn.active { background:#3b82f6; color:#fff; }\n" +
                ".cal-header { display:flex; justify-content:space-between; align-items:center; margin-bottom:14px; background:var(--card); padding:12px 18px; border-radius:12px; border:1px solid var(--border); }\n" +
                ".cal-nav { background:#334155; color:#fff; border:none; padding:6px 14px; border-radius:8px; cursor:pointer; font-weight:bold; }\n" +
                ".cal-grid { display:grid; grid-template-columns:repeat(7,1fr); gap:8px; }\n" +
                ".cal-dow { text-align:center; font-weight:bold; color:var(--muted); padding:6px 0; font-size:0.85rem; }\n" +
                ".cal-cell { background:var(--card); border:1px solid var(--border); border-radius:10px; min-height:115px; padding:8px; display:flex; flex-direction:column; gap:5px; }\n" +
                ".cal-cell.other-month { opacity:0.35; }\n" +
                ".cal-cell.today { border:2px solid #38bdf8; }\n" +
                ".cal-day-num { font-size:0.85rem; font-weight:bold; color:var(--muted); }\n" +
                ".badge { font-size:0.75rem; padding:3px 6px; border-radius:5px; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; cursor:pointer; font-weight:600; }\n" +
                ".b-stream { background:rgba(56,189,248,0.18); color:#7dd3fc; border-left:3px solid var(--stream); }\n" +
                ".b-goods { background:rgba(251,146,60,0.18); color:#fdba74; border-left:3px solid var(--goods); }\n" +
                ".b-event { background:rgba(192,132,252,0.18); color:#d8b4fe; border-left:3px solid var(--event); }\n" +
                ".b-other { background:rgba(148,163,184,0.15); color:#cbd5e1; border-left:3px solid var(--other); }\n" +
                ".card-list { display:grid; grid-template-columns:repeat(auto-fill,minmax(340px,1fr)); gap:16px; }\n" +
                ".card { background:var(--card); border:1px solid var(--border); border-radius:12px; padding:16px; display:flex; flex-direction:column; justify-content:space-between; gap:12px; }\n" +
                ".card-top { display:flex; justify-content:space-between; align-items:center; font-size:0.85rem; }\n" +
                ".card-date { font-weight:bold; color:#e2e8f0; }\n" +
                ".card-body { font-size:0.93rem; color:#f1f5f9; word-break:break-word; }\n" +
                ".card-foot { display:flex; justify-content:space-between; align-items:center; padding-top:10px; border-top:1px solid var(--border); font-size:0.8rem; color:var(--muted); }\n" +
                ".gcal-btn { text-decoration:none; background:#334155; color:#fff; padding:5px 10px; border-radius:6px; font-size:0.78rem; font-weight:bold; }\n" +
                ".hidden { display:none !important; }\n</style>\n</head>\n<body>\n<div class=\"container\">\n" +
                "<header>\n<div><h1>📅 配信・グッズ・イベントスケジュール</h1><p style=\"color:var(--muted);font-size:0.85rem;\">Java + GitHub Actions 自動更新ダッシュボード</p></div>\n" +
                "<div class=\"controls\">\n<div class=\"tab-group\" id=\"catTabs\">\n<button class=\"tab-btn active\" data-cat=\"ALL\">すべて</button>\n<button class=\"tab-btn\" data-cat=\"配信・動画\">🎥 配信のみ</button>\n<button class=\"tab-btn\" data-cat=\"グッズ・発売\">🛍️ グッズ・発売</button>\n<button class=\"tab-btn\" data-cat=\"イベント・告知\">🎪 イベント</button>\n</div>\n" +
                "<div class=\"view-toggle\" id=\"viewTabs\">\n<button class=\"tab-btn active\" data-view=\"calendar\">📅 カレンダー</button>\n<button class=\"tab-btn\" data-view=\"list\">📋 カード一覧</button>\n</div>\n</div>\n</header>\n" +
                "<div id=\"calendarSection\">\n<div class=\"cal-header\"><button class=\"cal-nav\" id=\"prevMonth\">◀ 前月</button><h2 id=\"monthLabel\" style=\"font-size:1.15rem;\"></h2><button class=\"cal-nav\" id=\"nextMonth\">翌月 ▶</button></div>\n<div class=\"cal-grid\" id=\"calGrid\"></div>\n</div>\n" +
                "<div id=\"listSection\" class=\"card-list hidden\"></div>\n</div>\n<script>\n" +
                "const EVENTS = " + jsonArray + ";\nlet currentCat = 'ALL', currentView = 'calendar', viewDate = new Date();\n" +
                "if (EVENTS.length > 0) { const last = EVENTS[EVENTS.length - 1].fullDate.split('/'); viewDate = new Date(parseInt(last[0]), parseInt(last[1]) - 1, 1); }\n" +
                "function catClass(c){ return c==='配信・動画'?'b-stream':c==='グッズ・発売'?'b-goods':c==='イベント・告知'?'b-event':'b-other'; }\n" +
                "function makeGCalUrl(ev){ const d = ev.fullDate.replace(/\\//g,''); return `https://calendar.google.com/calendar/render?action=TEMPLATE&text=${encodeURIComponent('['+ev.category+'] '+ev.content.slice(0,40))}&dates=${d}/${d}&details=${encodeURIComponent(ev.account+'\\n'+ev.content)}`; }\n" +
                "function getFiltered(){ return currentCat === 'ALL' ? EVENTS : EVENTS.filter(e => e.category === currentCat); }\n" +
                "function renderCalendar(){ const y = viewDate.getFullYear(), m = viewDate.getMonth(); document.getElementById('monthLabel').textContent = `${y}年 ${m+1}月`; const grid = document.getElementById('calGrid'); grid.innerHTML = ''; ['日','月','火','水','木','金','土'].forEach(d => { const el = document.createElement('div'); el.className='cal-dow'; el.textContent=d; grid.appendChild(el); }); const firstDay = new Date(y, m, 1).getDay(), daysInMonth = new Date(y, m+1, 0).getDate(), todayStr = new Date().toISOString().slice(0,10).replace(/-/g,'/'), filtered = getFiltered(); for(let i=0; i<firstDay; i++){ const empty = document.createElement('div'); empty.className='cal-cell other-month'; grid.appendChild(empty); } for(let d=1; d<=daysInMonth; d++){ const dateStr = `${y}/${String(m+1).padStart(2,'0')}/${String(d).padStart(2,'0')}`; const cell = document.createElement('div'); cell.className = 'cal-cell' + (dateStr===todayStr ? ' today' : ''); cell.innerHTML = `<div class=\"cal-day-num\">${d}</div>`; filtered.filter(e => e.fullDate === dateStr).forEach(ev => { const b = document.createElement('div'); b.className = 'badge ' + catClass(ev.category); b.textContent = (ev.time !== '時間未定' ? ev.time + ' ' : '') + ev.content; b.onclick = () => alert(`【${ev.category}】${ev.displayDate} ${ev.time}\\n\\n${ev.content}`); cell.appendChild(b); }); grid.appendChild(cell); } }\n" +
                "function renderList(){ const list = document.getElementById('listSection'); list.innerHTML = ''; const filtered = [...getFiltered()].reverse(); if(filtered.length === 0){ list.innerHTML = '<p style=\"color:var(--muted);\">該当する予定がありません。</p>'; return; } filtered.forEach(ev => { const card = document.createElement('div'); card.className = 'card'; card.innerHTML = `<div class=\"card-top\"><span class=\"card-date\">${ev.displayDate} ${ev.time}</span><span class=\"badge ${catClass(ev.category)}\">${ev.category}</span></div><div class=\"card-body\">${ev.content}</div><div class=\"card-foot\"><span>${ev.account}</span><a class=\"gcal-btn\" href=\"${makeGCalUrl(ev)}\" target=\"_blank\">＋Googleカレンダー</a></div>`; list.appendChild(card); }); }\n" +
                "function render(){ renderCalendar(); renderList(); document.getElementById('calendarSection').classList.toggle('hidden', currentView!=='calendar'); document.getElementById('listSection').classList.toggle('hidden', currentView!=='list'); }\n" +
                "document.querySelectorAll('#catTabs .tab-btn').forEach(btn => btn.onclick = () => { document.querySelectorAll('#catTabs .tab-btn').forEach(b=>b.classList.remove('active')); btn.classList.add('active'); currentCat = btn.dataset.cat; render(); });\n" +
                "document.querySelectorAll('#viewTabs .tab-btn').forEach(btn => btn.onclick = () => { document.querySelectorAll('#viewTabs .tab-btn').forEach(b=>b.classList.remove('active')); btn.classList.add('active'); currentView = btn.dataset.view; render(); });\n" +
                "document.getElementById('prevMonth').onclick = () => { viewDate.setMonth(viewDate.getMonth()-1); renderCalendar(); };\n" +
                "document.getElementById('nextMonth').onclick = () => { viewDate.setMonth(viewDate.getMonth()+1); renderCalendar(); };\nrender();\n</script>\n</body>\n</html>";

        Files.write(new File(HTML_FILE).toPath(), html.getBytes(StandardCharsets.UTF_8));
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "\\n").replace("</", "<\\/");
    }
}
