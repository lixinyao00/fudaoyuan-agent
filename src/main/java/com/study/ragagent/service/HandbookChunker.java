package com.study.ragagent.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class HandbookChunker {
    private static final int MAX_LENGTH = 600;
    private static final int MAX_HEADING_LENGTH = 160;
    private static final int FORCED_OVERLAP = 60;
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})[ \\t]+(.+?)\\s*$");
    private static final Pattern ARTICLE = Pattern.compile(
            "(?m)^#{1,6}[ \\t]+第[〇零一二三四五六七八九十百千两0-9]+条(?:[ \\t].*)?$");
    private static final Pattern FRONT_MATTER = Pattern.compile("\\A---[ \\t]*\\R(?s:.*?)^---[ \\t]*\\R", Pattern.MULTILINE);
    private static final Pattern PAGE = Pattern.compile("^第(\\d{1,4})页\\z");
    private static final Pattern ARTICLE_LINE = Pattern.compile("^(第[〇零一二三四五六七八九十百千两0-9]+条)[ \\t　]+(.+)$");
    private static final Pattern CHAPTER_LINE = Pattern.compile("^第[〇零一二三四五六七八九十百千两0-9]+章[ \\t　]+([^\\t，。；]{1,32})$");
    private static final Pattern NUMBERED_SECTION = Pattern.compile("^[一二三四五六七八九十]+、.+$");
    private static final Pattern APPENDIX_TITLE = Pattern.compile("^附件[：:].*$");
    private static final Pattern PAGE_NUMBER = Pattern.compile("^\\s*\\d{1,3}\\s*$");
    private static final Pattern RUNNING_HEADER = Pattern.compile("^\\s*2025\\s*年\\s*学生手册\\s*$");
    private static final Set<String> NON_ARTICLE_TITLES = Set.of(
            "高等学校学生行为准则", "清华大学学生文明公约", "清华大学本科体育课程的有关规定及要求",
            "清华大学本科生公共外语课程设置及修读管理办法");

    private HandbookChunker() {}

    static boolean isStructuredPolicy(String text) {
        return ARTICLE.matcher(text).find();
    }

    static List<String> split(String text) {
        var chunks = new ArrayList<String>();
        var headings = new ArrayList<Heading>();
        var body = new StringBuilder();
        for (String line : FRONT_MATTER.matcher(text).replaceFirst("").split("\\R")) {
            var match = HEADING.matcher(line);
            if (!match.matches()) {
                body.append(line).append('\n');
                continue;
            }

            appendSection(chunks, headings, body.toString().strip());
            body.setLength(0);
            int level = match.group(1).length();
            headings.removeIf(heading -> heading.level() >= level);
            headings.add(new Heading(level, match.group(2).strip()));
        }
        appendSection(chunks, headings, body.toString().strip());
        return chunks;
    }

    /**
     * Split page-preserving PDF text into regulation / chapter / article chunks.
     * The cleaned markdown handbook supplies the authoritative regulation order and
     * chapter / article counts; the PDF itself supplies the original wording.
     */
    static List<String> splitPdf(String pdfText, String structuredMarkdown) {
        var definitions = parseDefinitions(structuredMarkdown);
        if (definitions.isEmpty()) return List.of();
        var pages = parsePages(pdfText);
        var lines = new ArrayList<TextLine>();
        for (int page = 0; page < pages.size(); page++) {
            for (String raw : pages.get(page).split("\\R")) {
                String line = normalizeLine(raw);
                if (line.isBlank()) continue;
                if (page >= 2 && (PAGE_NUMBER.matcher(line).matches() || RUNNING_HEADER.matcher(line).matches())) continue;
                lines.add(new TextLine(page + 1, line));
            }
        }
        if (lines.isEmpty()) return List.of();

        var matches = new ArrayList<RegulationMatch>();
        int previous = -1;
        for (int index = 0; index < definitions.size(); index++) {
            var definition = definitions.get(index);
            int found = findTitle(lines, definition, previous + 1);
            if (found < 0) continue;
            matches.add(new RegulationMatch(index, definition, found));
            previous = found;
        }
        if (matches.isEmpty()) return List.of();

        int appendixStart = findAppendixStart(lines, matches.get(matches.size() - 1).line());
        var frontLines = new ArrayList<TextLine>();
        for (int i = 0; i < matches.get(0).line(); i++) {
            String text = lines.get(i).text();
            if (i < 4 && text.matches(".*(手\\s*册|20\\s*2\\s*5).*")) continue;
            frontLines.add(lines.get(i));
        }

        var chunks = new ArrayList<String>();
        for (int m = 0; m < matches.size(); m++) {
            var match = matches.get(m);
            int start = match.line();
            int end = m + 1 < matches.size() ? matches.get(m + 1).line() : (appendixStart >= 0 ? appendixStart : lines.size());
            int bodyStart = titleEnd(lines, start, match.definition().title());
            splitRegulation(chunks, match.definition(), lines.subList(Math.max(start, bodyStart), end));
        }
        if (appendixStart >= 0) appendAppendix(chunks, lines.subList(appendixStart, lines.size()));
        if (!frontLines.isEmpty()) {
            String front = joinLines(frontLines);
            if (!chunks.isEmpty() && chunks.get(0).startsWith("清华大学章程\\n序言\\n")) {
                String first = chunks.remove(0);
                chunks.add(0, first.substring(0, first.indexOf("\\n\\n") + 2) + front + "\\n" + first.substring(first.indexOf("\\n\\n") + 2));
            }
        }
        return chunks;
    }

    private static int findAppendixStart(List<TextLine> lines, int lastRegulationLine) {
        for (int i = lastRegulationLine + 1; i < lines.size(); i++) {
            String text = normalizeTitle(lines.get(i).text());
            String joined = text;
            if (i + 1 < lines.size()) joined += normalizeTitle(lines.get(i + 1).text());
            if (joined.contains("本科专业设置") || joined.contains("授予学士学位专业一览表") || text.equals("附录")) {
                return i - 1 >= lastRegulationLine ? i - 1 : i;
            }
        }
        return -1;
    }

    private static List<RegulationDefinition> parseDefinitions(String markdown) {
        var definitions = new ArrayList<RegulationDefinition>();
        RegulationBuilder current = null;
        for (String line : markdown.split("\\R")) {
            if (line.startsWith("# ")) {
                if (current != null) definitions.add(current.build());
                current = new RegulationBuilder(normalizeTitle(line.substring(2)));
            } else if (current != null && line.startsWith("## ")) {
                String title = line.substring(3).strip();
                if (!title.equals("序言")) current.chapters.add(new ChapterDefinition(title));
            } else if (current != null && line.startsWith("### ")) {
                if (!current.chapters.isEmpty()) {
                    var last = current.chapters.get(current.chapters.size() - 1);
                    last.articles++;
                }
                current.articles++;
            }
        }
        if (current != null) definitions.add(current.build());
        return definitions;
    }

    private static List<String> parsePages(String text) {
        var pages = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        for (String line : text.replace("\r", "").split("\n", -1)) {
            Matcher marker = PAGE.matcher(line.strip());
            if (marker.matches()) {
                pages.add(current.toString());
                current.setLength(0);
            } else {
                current.append(line).append('\n');
            }
        }
        if (!current.isEmpty()) pages.add(current.toString());
        return pages;
    }

    private static String normalizeLine(String line) {
        return line.replace('\u3000', ' ').replace('\u00A0', ' ').replaceAll("^[ \\t]+|[ \\t]+$", "");
    }

    private static String normalizeTitle(String title) {
        return title.replaceAll("[\\s\\u3000]+", "")
                .replace('（', '(').replace('）', ')').replace("\u2026", "");
    }

    private static int findTitle(List<TextLine> lines, RegulationDefinition definition, int from) {
        String title = definition.title();
        String compact = normalizeTitle(title);
        for (int i = from; i < lines.size(); i++) {
            String line = normalizeTitle(lines.get(i).text());
            if (line.equals(title) || line.equals(compact)) return i;
            // The PDF prints each regulation title on its own line. Match a title that
            // begins the line, but only when the remainder looks like a subtitle or
            // continuation — never a table-of-contents entry, which starts with a
            // numeral and contains leader dots / page numbers.
            if (compact.length() >= 6 && line.startsWith(compact) && !line.contains("…")
                    && !line.matches(".*\\d{1,3}$")) return i;
            if (i + 1 < lines.size()) {
                String joined = line + normalizeTitle(lines.get(i + 1).text());
                if (joined.equals(compact)) return i;
                if (joined.length() > compact.length() && joined.startsWith(compact) && compact.length() >= 6
                        && !joined.contains("…")) return i;
            }
        }
        return -1;
    }

    private static int titleEnd(List<TextLine> lines, int start, String title) {
        String compact = normalizeTitle(title);
        String combined = normalizeTitle(lines.get(start).text());
        int next = start + 1;
        while (combined.length() < compact.length() && next < lines.size()) {
            combined += normalizeTitle(lines.get(next).text());
            next++;
        }
        return combined.startsWith(compact) ? next : start + 1;
    }

    private static int chapterLabel(String line) {
        String text = line.replaceAll("\\s+", " ").strip();
        if (CHAPTER_LINE.matcher(text).matches() || text.matches("^第[〇零一二三四五六七八九十百千两0-9]+章[ \\t]+.+")) return 1;
        if (text.equals("序言")) return 1;
        if (APPENDIX_TITLE.matcher(text).matches()) return 1;
        return 0;
    }

    private static void splitRegulation(List<String> chunks, RegulationDefinition definition, List<TextLine> body) {
        var chapterLines = new ArrayList<Integer>();
        var articleLines = new ArrayList<Integer>();
        for (int i = 0; i < body.size(); i++) {
            String line = body.get(i).text();
            if (chapterLabel(line) > 0) chapterLines.add(i);
            if (ARTICLE_LINE.matcher(line).find() || NUMBERED_SECTION.matcher(line).matches()) articleLines.add(i);
        }

        if (definition.articles() == 0 || NON_ARTICLE_TITLES.contains(definition.title())) {
            appendSection(chunks, List.of(new Heading(1, definition.title())), joinPageText(body, 0, body.size()));
            return;
        }

        if (articleLines.isEmpty()) {
            // Regulations such as 图书馆有关规定 use numbered sections instead of articles.
            for (int from = 0; from < body.size();) {
                int next = nextArticleLine(body, from + 1);
                int end = next < 0 ? body.size() : next;
                var lines = new ArrayList<TextLine>();
                for (int k = from; k < end; k++) {
                    if (chapterLabel(body.get(k).text()) > 0) break;
                    lines.add(body.get(k));
                }
                String heading = chapterLabel(body.get(from).text()) > 0 ? body.get(from).text() : definition.title();
                if (!lines.isEmpty()) appendSection(chunks, List.of(new Heading(1, heading)), joinPageText(lines, 0, lines.size()));
                if (next < 0) break;
                from = next;
            }
            return;
        }

        List<ChapterDefinition> chapters = definition.chapters();
        String currentChapter = chapters.isEmpty() ? "" : chapters.get(0).title;
        var currentText = new ArrayList<TextLine>();
        var hasArticle = false;
        for (int i = 0; i < body.size(); i++) {
            String line = body.get(i).text();
            var article = ARTICLE_LINE.matcher(line);
            boolean isArticle = article.matches() || NUMBERED_SECTION.matcher(line).matches();
            boolean isChapterHeading = CHAPTER_LINE.matcher(line.replaceAll("\\s+", " ")).matches()
                    || line.replaceAll("\\s+", " ").matches("^第[〇零一二三四五六七八九十百千两0-9]+章[ \\t]+.+");
            if (line.equals("序言")) {
                currentChapter = "序言";
                currentText.add(body.get(i));
                continue;
            }
            if (isChapterHeading) continue;
            if (isArticle) {
                String label = article.matches() ? article.group(1) : "";
                if (hasArticle && !currentText.isEmpty()) {
                    appendSection(chunks, headingOf(definition.title(), currentChapter), joinPageText(currentText));
                    currentText.clear();
                }
                if (!label.isBlank()) {
                    String articleChapter = chapterForArticle(definition, label);
                    if (!articleChapter.isBlank()) currentChapter = articleChapter;
                }
                currentText.add(new TextLine(body.get(i).page(), line));
                hasArticle = true;
            } else {
                currentText.add(body.get(i));
            }
        }
        if (!currentText.isEmpty()) {
            appendSection(chunks, headingOf(definition.title(), currentChapter), joinPageText(currentText));
        }
    }

    private static List<Heading> headingOf(String title, String chapter) {
        var headings = new ArrayList<Heading>();
        headings.add(new Heading(1, title));
        if (chapter != null && !chapter.isBlank()) headings.add(new Heading(1, chapter));
        return headings;
    }

    private static String chapterForArticle(RegulationDefinition definition, String articleLabel) {
        if (articleLabel.startsWith("第") && articleLabel.endsWith("条")) {
            int ordinal = chineseOrdinal(articleLabel.substring(1, articleLabel.length() - 1));
            int pass = 0;
            for (ChapterDefinition chapter : definition.chapters) {
                if (chapter.articles == 0) continue;
                pass += chapter.articles;
                if (ordinal <= pass) return chapter.title;
            }
        }
        return "";
    }

    private static int chineseOrdinal(String value) {
        int total = 0;
        int current = 0;
        for (char c : value.toCharArray()) {
            if (c == '零' || c == '〇') {
                current = 0;
            } else if (c == '十') {
                total += (current == 0 ? 1 : current) * 10;
                current = 0;
            } else if (c == '百') {
                total += (current == 0 ? 1 : current) * 100;
                current = 0;
            } else if (c == '千') {
                total += (current == 0 ? 1 : current) * 1000;
                current = 0;
            } else {
                int digit = "一二三四五六七八九".indexOf(c) + 1;
                if (digit > 0) current = digit;
            }
        }
        return total + current;
    }

    private static void appendAppendix(List<String> chunks, List<TextLine> body) {
        String title = "附录 2025－2026 学年度清华大学本科专业设置";
        var sections = new ArrayList<List<TextLine>>();
        var current = new ArrayList<TextLine>();
        String currentTitle = title;
        var titles = new ArrayList<String>();
        for (TextLine line : body) {
            String compact = normalizeTitle(line.text());
            if (compact.startsWith("附") && compact.contains("录") && compact.length() <= 8) continue;
            boolean startsSection = compact.contains("本科毕业生授予学士学位专业一览表")
                    || compact.contains("本科专业设置")
                    || compact.startsWith("清华大学课程编号说明")
                    || compact.equals("清华大学学生开课单位编号对照表")
                    || compact.contains("开课单位编号对照表")
                    || compact.contains("学生上课时间表")
                    || compact.startsWith("清华大学学生选课时间安排");
            if (startsSection && !current.isEmpty()) {
                if (current.size() > 1 || currentTitle.equals("附录 2025－2026 学年度清华大学本科专业设置")) {
                    sections.add(new ArrayList<>(current));
                    titles.add(currentTitle);
                }
                current.clear();
            }
            if (startsSection) {
                if (compact.contains("本科毕业生授予学士学位专业一览表")) currentTitle = "附录 本科毕业生授予学士学位专业一览表";
                else if (compact.contains("本科专业设置")) currentTitle = "附录 2025－2026 学年度清华大学本科专业设置";
                else if (compact.contains("课程编号说明")) currentTitle = "附录 清华大学课程编号说明";
                else if (compact.contains("开课单位编号对照表")) currentTitle = "附录 开课单位编号对照表";
                else if (compact.contains("学生上课时间表")) currentTitle = "附录 清华大学学生上课时间表";
                else currentTitle = "附录 清华大学学生选课时间安排";
                continue;
            }
            current.add(line);
        }
        if (!current.isEmpty()) {
            sections.add(current);
            titles.add(currentTitle);
        }
        for (int i = 0; i < sections.size(); i++) {
            appendSection(chunks, List.of(new Heading(1, titles.get(i))), joinPageText(sections.get(i)));
        }
    }

    private static List<Heading> parseHeadingPath(String path) {
        var headings = new ArrayList<Heading>();
        for (String part : path.split("\\n")) if (!part.isBlank()) headings.add(new Heading(1, part));
        return headings;
    }

    private static int nextArticleLine(List<TextLine> body, int from) {
        for (int i = from; i < body.size(); i++) {
            if (LOOKS_ARTICLE_START.matcher(body.get(i).text()).find()) return i;
        }
        return -1;
    }

    private static final Pattern LOOKS_ARTICLE_START = Pattern.compile("^(?:第[〇零一二三四五六七八九十百千两0-9]+条[ \\t　]+|[一二三四五六七八九十]+、)");

    private static String headingPath(String title, String chapter, String article) {
        var parts = new ArrayList<String>();
        if (!title.isBlank()) parts.add(title);
        if (chapter != null && !chapter.isBlank()) parts.add(chapter);
        if (article != null && !article.isBlank()) parts.add(article);
        return String.join("\n", parts);
    }

    private static String joinLines(List<TextLine> lines) {
        return joinPageText(lines, 0, lines.size());
    }

    private static String joinPageText(List<TextLine> lines) {
        return joinPageText(lines, 0, lines.size());
    }

    private static String joinPageText(List<TextLine> lines, int from, int to) {
        var text = new StringBuilder();
        for (int i = from; i < Math.min(to, lines.size()); i++) {
            if (i > from && lines.get(i).page() != lines.get(i - 1).page()) {
                text.append("\n[PDF 第 ").append(lines.get(i).page()).append(" 页]\n");
            }
            text.append(lines.get(i).text()).append('\n');
        }
        return text.toString().strip();
    }

    private static void appendSegment(List<String> chunks, String heading, String text) {
        if (text.isBlank()) return;
        appendSection(chunks, parseHeadingPath(heading), text);
    }

    private static void appendSection(List<String> chunks, List<Heading> headings, String body) {
        if (body.isBlank()) return;
        String path = headings.stream().map(Heading::title).collect(Collectors.joining("\n"));
        if (path.length() > MAX_HEADING_LENGTH) {
            path = headings.get(headings.size() - 1).title();
            if (path.length() > MAX_HEADING_LENGTH) {
                path = path.substring(0, safeEnd(path, MAX_HEADING_LENGTH - 1)) + "…";
            }
        }
        String prefix = path.isEmpty() ? "" : path + "\n\n";
        int capacity = MAX_LENGTH - prefix.length();
        int start = 0;
        while (start < body.length()) {
            int limit = Math.min(start + capacity, body.length());
            int end = limit;
            boolean forced = false;
            if (limit < body.length()) {
                end = findBoundary(body, start + capacity / 2, limit);
                forced = end == limit && !isBoundary(body.charAt(limit - 1));
                end = safeEnd(body, end);
            }

            String section = body.substring(start, end).strip();
            if (!section.isEmpty()) chunks.add(prefix + section);
            if (end == body.length()) break;
            start = forced ? safeEnd(body, end - FORCED_OVERLAP) : end;
        }
    }

    private static int findBoundary(String text, int earliest, int limit) {
        for (int index = limit - 1; index >= earliest; index--) {
            if (isBoundary(text.charAt(index))) return index + 1;
        }
        return limit;
    }

    private static boolean isBoundary(char value) {
        return "\n。！？!?；;".indexOf(value) >= 0;
    }

    private static int safeEnd(String text, int index) {
        return index < text.length() && Character.isLowSurrogate(text.charAt(index)) ? index - 1 : index;
    }

    private record Heading(int level, String title) {}
    private record TextLine(int page, String text) {}
    private record RegulationDefinition(String title, List<ChapterDefinition> chapters, int articles) {}
    private record RegulationMatch(int index, RegulationDefinition definition, int line) {}

    private static final class ChapterDefinition {
        final String title;
        int articles;
        ChapterDefinition(String title) { this.title = title; }
    }

    private static final class RegulationBuilder {
        final String title;
        final List<ChapterDefinition> chapters = new ArrayList<>();
        int articles;
        RegulationBuilder(String title) { this.title = title; }
        RegulationDefinition build() { return new RegulationDefinition(title, List.copyOf(chapters), articles); }
    }
}
