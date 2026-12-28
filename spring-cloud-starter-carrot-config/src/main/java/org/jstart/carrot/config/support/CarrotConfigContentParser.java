package org.jstart.carrot.config.support;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置内容解析器。
 * <p>
 * 将配置中心返回的文本内容（如 YAML / properties）解析为扁平化的 {@code key -> value} 结构，
 * 以便写入 {@link org.springframework.core.env.PropertySource}。
 * </p>
 */
public final class CarrotConfigContentParser {
    private CarrotConfigContentParser() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * 将指定配置文件内容解析为可写入 Environment 的属性 Map。
     *
     * @param dataId      配置文件标识（通常包含扩展名，例如 application.yml）
     * @param content     配置文本内容
     * @param contentType 内容类型（例如 text/yaml、text/plain 等）
     * @return 扁平化后的属性 Map
     */
    public static Map<String, Object> parseToProperties(String dataId, String content, String contentType) {
        String did = dataId == null ? "" : dataId.trim().toLowerCase();
        String ct = contentType == null ? "" : contentType.trim().toLowerCase();
        boolean yaml = did.endsWith(".yml") || did.endsWith(".yaml") || ct.contains("yaml") || ct.contains("yml");
        if (yaml) {
            return parseYamlToProperties(content);
        }
        boolean properties = did.endsWith(".properties") || ct.contains("properties");
        if (properties) {
            return parsePropertiesToMap(content);
        }
        return parsePropertiesToMap(content);
    }

    /**
     * 将 YAML 文本解析为扁平化属性。
     * <p>
     * 支持嵌套映射、块级列表（以 {@code -} 开头）以及行内列表（{@code [a, b]}）、行内映射（{@code {k: v}}）。
     * 列表会被展开为 {@code key[0]=value} 形式的索引键，以便 Spring Boot Binder 绑定为集合。
     * </p>
     *
     * @param yamlText YAML 文本
     * @return 扁平化后的属性 Map
     */
    private static Map<String, Object> parseYamlToProperties(String yamlText) {
        if (yamlText == null || yamlText.isBlank()) {
            return Map.of();
        }
        List<YamlLine> lines = parseYamlLines(yamlText);
        if (lines.isEmpty()) {
            return Map.of();
        }
        YamlCursor cursor = new YamlCursor(lines);
        Object root = parseYamlBlock(cursor, lines.get(0).indent());
        Map<String, Object> out = new LinkedHashMap<>();
        flatten("", root, out);
        return out;
    }

    /**
     * 预处理 YAML 文本：去除注释、空行与文档分隔符，并记录每行缩进。
     *
     * @param yamlText YAML 文本
     * @return 有效行列表
     */
    private static List<YamlLine> parseYamlLines(String yamlText) {
        List<YamlLine> lines = new ArrayList<>();
        for (String rawLine : yamlText.split("\\r?\\n")) {
            if (rawLine == null) {
                continue;
            }
            String line = stripComment(rawLine);
            if (line.isBlank()) {
                continue;
            }
            String trimmed = line.trim();
            if ("---".equals(trimmed) || "...".equals(trimmed)) {
                continue;
            }
            lines.add(new YamlLine(countLeadingSpaces(line), trimmed));
        }
        return lines;
    }

    /**
     * 根据首行形态解析一个 YAML 块（映射或列表）。
     *
     * @param cursor 行游标
     * @param indent 块缩进
     * @return 解析结果（Map 或 List）
     */
    private static Object parseYamlBlock(YamlCursor cursor, int indent) {
        if (isSequenceItem(cursor.peek().text())) {
            return parseYamlSequence(cursor, indent);
        }
        return parseYamlMapping(cursor, indent);
    }

    /**
     * 解析缩进一致的映射块。
     *
     * @param cursor 行游标
     * @param indent 映射缩进
     * @return 映射结果
     */
    private static Map<String, Object> parseYamlMapping(YamlCursor cursor, int indent) {
        Map<String, Object> map = new LinkedHashMap<>();
        while (cursor.hasNext()) {
            YamlLine line = cursor.peek();
            if (line.indent() < indent) {
                break;
            }
            if (line.indent() > indent) {
                cursor.next();
                continue;
            }
            if (isSequenceItem(line.text())) {
                break;
            }
            cursor.next();
            putYamlMappingEntry(cursor, map, indent, line.text());
        }
        return map;
    }

    /**
     * 解析一个映射键值对，若值块为空则继续解析其子块。
     *
     * @param cursor    行游标
     * @param map       目标映射
     * @param indent    当前映射缩进
     * @param entryText 键值对文本（{@code key: value} 或 {@code key:}）
     */
    private static void putYamlMappingEntry(YamlCursor cursor, Map<String, Object> map, int indent, String entryText) {
        int colon = findKeyColon(entryText);
        if (colon <= 0) {
            return;
        }
        String key = unquote(entryText.substring(0, colon).trim());
        if (key.isEmpty()) {
            return;
        }
        String after = entryText.substring(colon + 1).trim();
        if (after.isEmpty()) {
            if (hasYamlChild(cursor, indent)) {
                map.put(key, parseYamlBlock(cursor, cursor.peek().indent()));
            }
            return;
        }
        map.put(key, parseYamlValue(after));
    }

    /**
     * 解析块级列表（每项以 {@code -} 开头）。
     *
     * @param cursor 行游标
     * @param indent 列表缩进
     * @return 列表结果
     */
    private static List<Object> parseYamlSequence(YamlCursor cursor, int indent) {
        List<Object> list = new ArrayList<>();
        while (cursor.hasNext()) {
            YamlLine line = cursor.peek();
            if (line.indent() < indent) {
                break;
            }
            if (line.indent() > indent) {
                cursor.next();
                continue;
            }
            if (!isSequenceItem(line.text())) {
                break;
            }
            cursor.next();
            int contentOffset = 1;
            while (contentOffset < line.text().length() && line.text().charAt(contentOffset) == ' ') {
                contentOffset++;
            }
            String rest = line.text().substring(contentOffset).trim();
            if (rest.isEmpty()) {
                list.add(hasYamlChild(cursor, indent) ? parseYamlBlock(cursor, cursor.peek().indent()) : "");
            } else if (findKeyColon(rest) > 0) {
                // 列表项为映射（如 "- name: a"），首对键值在行内，后续键值在更深缩进的行上
                int itemIndent = indent + contentOffset;
                Map<String, Object> item = new LinkedHashMap<>();
                putYamlMappingEntry(cursor, item, itemIndent, rest);
                if (cursor.hasNext() && cursor.peek().indent() > indent
                        && !isSequenceItem(cursor.peek().text())) {
                    Object more = parseYamlMapping(cursor, cursor.peek().indent());
                    if (more instanceof Map<?, ?> moreMap) {
                        for (Map.Entry<?, ?> entry : moreMap.entrySet()) {
                            item.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                    }
                }
                list.add(item);
            } else {
                list.add(parseYamlValue(rest));
            }
        }
        return list;
    }

    /**
     * 判断游标下一行是否属于当前键的子块。
     *
     * @param cursor 行游标
     * @param indent 当前键所在映射的缩进
     * @return 存在子块返回 true
     */
    private static boolean hasYamlChild(YamlCursor cursor, int indent) {
        if (!cursor.hasNext()) {
            return false;
        }
        YamlLine next = cursor.peek();
        return next.indent() > indent || (next.indent() == indent && isSequenceItem(next.text()));
    }

    /**
     * 解析行内取值：行内列表、行内映射或普通标量。
     *
     * @param text 值文本
     * @return 解析结果
     */
    private static Object parseYamlValue(String text) {
        String v = text.trim();
        if (v.startsWith("[") && v.endsWith("]")) {
            return parseYamlFlowList(v.substring(1, v.length() - 1));
        }
        if (v.startsWith("{") && v.endsWith("}")) {
            return parseYamlFlowMap(v.substring(1, v.length() - 1));
        }
        return unquote(v);
    }

    /**
     * 解析行内列表（{@code a, b, c}）。
     *
     * @param body 方括号内部文本
     * @return 列表结果
     */
    private static List<Object> parseYamlFlowList(String body) {
        List<Object> list = new ArrayList<>();
        for (String item : splitYamlFlow(body)) {
            String s = item.trim();
            if (s.isEmpty()) {
                continue;
            }
            list.add(parseYamlValue(s));
        }
        return list;
    }

    /**
     * 解析行内映射（{@code k: v, k2: v2}）。
     *
     * @param body 花括号内部文本
     * @return 映射结果
     */
    private static Map<String, Object> parseYamlFlowMap(String body) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (String item : splitYamlFlow(body)) {
            String s = item.trim();
            if (s.isEmpty()) {
                continue;
            }
            int colon = findKeyColon(s);
            if (colon <= 0) {
                colon = s.indexOf(':');
            }
            if (colon <= 0) {
                continue;
            }
            String key = unquote(s.substring(0, colon).trim());
            String after = s.substring(colon + 1).trim();
            if (!key.isEmpty()) {
                map.put(key, parseYamlValue(after));
            }
        }
        return map;
    }

    /**
     * 按顶层逗号切分行内集合内容（忽略引号与嵌套括号内的逗号）。
     *
     * @param body 行内集合内容
     * @return 切分后的片段
     */
    private static List<String> splitYamlFlow(String body) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (inDouble) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (c == '"') {
                inDouble = true;
            } else if (c == '\'') {
                inSingle = true;
            } else if (c == '[' || c == '{') {
                depth++;
            } else if (c == ']' || c == '}') {
                depth--;
            } else if (c == ',' && depth == 0) {
                parts.add(body.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(body.substring(start));
        return parts;
    }

    /**
     * 将解析出的树形结构展开为点分隔的扁平键，列表元素使用 {@code [index]} 形式。
     *
     * @param prefix 当前键前缀
     * @param value  当前节点
     * @param out    输出 Map
     */
    private static void flatten(String prefix, Object value, Map<String, Object> out) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                if (key.isEmpty()) {
                    continue;
                }
                String next = prefix.isEmpty() ? key : prefix + "." + key;
                flatten(next, entry.getValue(), out);
            }
            return;
        }
        if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                flatten(prefix + "[" + i + "]", list.get(i), out);
            }
            return;
        }
        if (value == null || prefix.isEmpty()) {
            return;
        }
        out.put(prefix, value);
    }

    /**
     * 判断文本是否为块级列表项（{@code -} 或 {@code - xxx}）。
     *
     * @param text 行文本
     * @return 是否为列表项
     */
    private static boolean isSequenceItem(String text) {
        return "-".equals(text) || text.startsWith("- ");
    }

    /**
     * 查找键值分隔冒号（冒号需位于引号外，且后面为空格或行尾）。
     *
     * @param s 文本
     * @return 冒号下标，未找到返回 -1
     */
    private static int findKeyColon(String s) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inDouble) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (c == '"') {
                inDouble = true;
            } else if (c == '\'') {
                inSingle = true;
            } else if (c == ':' && (i == s.length() - 1 || s.charAt(i + 1) == ' ')) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 将 properties 格式文本解析为 Map。
     * <p>
     * 支持 {@code key=value} 与 {@code key: value} 两种分隔符；忽略空行与以 {@code #}/{@code !} 开头的注释行。
     * </p>
     *
     * @param text properties 文本
     * @return 属性 Map
     */
    private static Map<String, Object> parsePropertiesToMap(String text) {
        if (text == null || text.isBlank()) {
            return Map.of();
        }
        Map<String, Object> out = new HashMap<>();
        for (String raw : text.split("\\r?\\n")) {
            if (raw == null) {
                continue;
            }
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) {
                continue;
            }
            int idx = line.indexOf('=');
            int idx2 = line.indexOf(':');
            int sep;
            if (idx < 0) {
                sep = idx2;
            } else if (idx2 < 0) {
                sep = idx;
            } else {
                sep = Math.min(idx, idx2);
            }
            if (sep <= 0) {
                continue;
            }
            String key = line.substring(0, sep).trim();
            String value = line.substring(sep + 1).trim();
            if (!key.isEmpty()) {
                out.put(key, value);
            }
        }
        return out;
    }

    /**
     * 去除 YAML 行内注释（引号外、且前面为空白或以 {@code #} 开头的内容）。
     *
     * @param line 原始行
     * @return 去除注释后的字符串
     */
    private static String stripComment(String line) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inDouble) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (c == '"') {
                inDouble = true;
            } else if (c == '\'') {
                inSingle = true;
            } else if (c == '#' && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    /**
     * 统计行首空格数量，用于计算 YAML 缩进级别。
     *
     * @param s 行文本
     * @return 行首空格数量
     */
    private static int countLeadingSpaces(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == ' ') {
            i++;
        }
        return i;
    }

    /**
     * 去除首尾成对的单引号或双引号，并处理转义。
     *
     * @param s 原始字符串
     * @return 去引号后的字符串
     */
    private static String unquote(String s) {
        String v = s.trim();
        if (v.length() >= 2) {
            char a = v.charAt(0);
            char b = v.charAt(v.length() - 1);
            if (a == '"' && b == '"') {
                return unescapeDoubleQuoted(v.substring(1, v.length() - 1));
            }
            if (a == '\'' && b == '\'') {
                return v.substring(1, v.length() - 1).replace("''", "'");
            }
        }
        return v;
    }

    /**
     * 处理双引号字符串中的常见转义序列。
     *
     * @param body 引号内部文本
     * @return 反转义后的字符串
     */
    private static String unescapeDoubleQuoted(String body) {
        StringBuilder sb = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c != '\\' || i + 1 >= body.length()) {
                sb.append(c);
                continue;
            }
            char next = body.charAt(++i);
            switch (next) {
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                default -> sb.append('\\').append(next);
            }
        }
        return sb.toString();
    }

    private record YamlLine(int indent, String text) {
    }

    private static final class YamlCursor {
        private final List<YamlLine> lines;
        private int pos;

        private YamlCursor(List<YamlLine> lines) {
            this.lines = lines;
        }

        private boolean hasNext() {
            return pos < lines.size();
        }

        private YamlLine peek() {
            return lines.get(pos);
        }

        private YamlLine next() {
            return lines.get(pos++);
        }
    }
}
