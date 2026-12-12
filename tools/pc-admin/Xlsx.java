import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Writes a real .xlsx workbook without a library: an xlsx file is a zip of small XML parts.
 * Excel, LibreOffice and Google Sheets all open the result, so the admin can sort the rows,
 * add them up or draw a chart instead of printing a picture of the page.
 *
 * A sheet is a list of rows. A cell is text (String) or a number (Number); null leaves the
 * cell empty. Marking a row as a header makes it bold on a light fill, and freeze keeps the
 * first rows on screen while the table scrolls.
 */
final class Xlsx {

    private static final String DECL = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
    private static final String MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String RELS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

    /** Cell styles in xl/styles.xml: 0 normal, 1 header, 2 title, 3 one decimal number. */
    private static final int STYLE_NORMAL = 0;
    private static final int STYLE_HEADER = 1;
    private static final int STYLE_TITLE = 2;
    private static final int STYLE_NUMBER = 3;

    private final List<Sheet> sheets = new ArrayList<>();
    private final String title;

    private Xlsx(String title) {
        this.title = title == null ? "" : title;
    }

    static Xlsx create(String title) {
        return new Xlsx(title);
    }

    /** Adds a sheet. Excel allows 31 characters and no [ ] : * ? / \ in a name, so it is cleaned. */
    Sheet sheet(String name) {
        Sheet sheet = new Sheet(uniqueName(name));
        sheets.add(sheet);
        return sheet;
    }

    byte[] bytes() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
            entry(zip, "[Content_Types].xml", contentTypes());
            entry(zip, "_rels/.rels", ROOT_RELS);
            entry(zip, "docProps/core.xml", core());
            entry(zip, "docProps/app.xml", APP);
            entry(zip, "xl/workbook.xml", workbook());
            entry(zip, "xl/_rels/workbook.xml.rels", workbookRels());
            entry(zip, "xl/styles.xml", STYLES);
            for (int i = 0; i < sheets.size(); i++) {
                entry(zip, "xl/worksheets/sheet" + (i + 1) + ".xml", sheetXml(sheets.get(i)));
            }
        }
        return buffer.toByteArray();
    }

    static final class Sheet {
        final String name;
        private final List<Row> rows = new ArrayList<>();
        private int[] widths;
        private int freezeRows;

        private Sheet(String name) {
            this.name = name;
        }

        /** A bold heading row, normally the first row of a table. */
        Sheet header(Object... cells) {
            rows.add(new Row(STYLE_HEADER, cells));
            return this;
        }

        /** A large bold row, used for the report name. */
        Sheet title(Object... cells) {
            rows.add(new Row(STYLE_TITLE, cells));
            return this;
        }

        Sheet row(Object... cells) {
            rows.add(new Row(STYLE_NORMAL, cells));
            return this;
        }

        Sheet blank() {
            return row();
        }

        /** Column widths in characters. Without this each column fits its widest cell. */
        Sheet widths(int... widths) {
            this.widths = widths;
            return this;
        }

        /** Keeps the first [count] rows visible while the table scrolls. */
        Sheet freeze(int count) {
            this.freezeRows = count;
            return this;
        }
    }

    private static final class Row {
        final int style;
        final Object[] cells;

        Row(int style, Object[] cells) {
            this.style = style;
            this.cells = cells;
        }
    }

    private String uniqueName(String name) {
        String base = cleanName(name);
        String candidate = base;
        for (int n = 2; ; n++) {
            boolean taken = false;
            for (Sheet sheet : sheets) {
                if (sheet.name.equalsIgnoreCase(candidate)) {
                    taken = true;
                    break;
                }
            }
            if (!taken) return candidate;
            String suffix = " " + n;
            candidate = base.length() + suffix.length() > 31
                ? base.substring(0, 31 - suffix.length()) + suffix
                : base + suffix;
        }
    }

    private static String cleanName(String name) {
        String out = name == null ? "" : name.replaceAll("[\\[\\]:*?/\\\\]", " ").trim();
        if (out.length() > 31) out = out.substring(0, 31).trim();
        return out.isEmpty() ? "Sheet" : out;
    }

    private static void entry(ZipOutputStream zip, String path, String xml) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    // ------------------------------------------------------------ workbook parts

    private String contentTypes() {
        StringBuilder xml = new StringBuilder(DECL);
        xml.append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">")
            .append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>")
            .append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>")
            .append("<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>")
            .append("<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>")
            .append("<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>")
            .append("<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>");
        for (int i = 1; i <= sheets.size(); i++) {
            xml.append("<Override PartName=\"/xl/worksheets/sheet").append(i).append(".xml\" ")
                .append("ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
        }
        return xml.append("</Types>").toString();
    }

    private static final String ROOT_RELS = DECL
        + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
        + "<Relationship Id=\"rId1\" Type=\"" + RELS + "/officeDocument\" Target=\"xl/workbook.xml\"/>"
        + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/>"
        + "<Relationship Id=\"rId3\" Type=\"" + RELS + "/extended-properties\" Target=\"docProps/app.xml\"/>"
        + "</Relationships>";

    private static final String APP = DECL
        + "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\">"
        + "<Application>Curbox Admin</Application>"
        + "</Properties>";

    /** Header bold on grey, title bold and larger, and numbers with one decimal. */
    private static final String STYLES = DECL
        + "<styleSheet xmlns=\"" + MAIN + "\">"
        + "<numFmts count=\"1\"><numFmt numFmtId=\"164\" formatCode=\"0.0\"/></numFmts>"
        + "<fonts count=\"3\">"
        + "<font><sz val=\"11\"/><name val=\"Calibri\"/></font>"
        + "<font><b/><sz val=\"11\"/><name val=\"Calibri\"/></font>"
        + "<font><b/><sz val=\"14\"/><name val=\"Calibri\"/></font>"
        + "</fonts>"
        + "<fills count=\"3\">"
        + "<fill><patternFill patternType=\"none\"/></fill>"
        + "<fill><patternFill patternType=\"gray125\"/></fill>"
        + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFF2F2F2\"/><bgColor indexed=\"64\"/></patternFill></fill>"
        + "</fills>"
        + "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>"
        + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
        + "<cellXfs count=\"4\">"
        + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
        + "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\"/>"
        + "<xf numFmtId=\"0\" fontId=\"2\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyFont=\"1\"/>"
        + "<xf numFmtId=\"164\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>"
        + "</cellXfs>"
        + "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
        + "</styleSheet>";

    private String core() {
        String now = DateTimeFormatter.ISO_INSTANT.format(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        return DECL
            + "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\""
            + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:dcterms=\"http://purl.org/dc/terms/\""
            + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
            + "<dc:title>" + esc(title) + "</dc:title>"
            + "<dc:creator>Curbox Admin</dc:creator>"
            + "<cp:lastModifiedBy>Curbox Admin</cp:lastModifiedBy>"
            + "<dcterms:created xsi:type=\"dcterms:W3CDTF\">" + now + "</dcterms:created>"
            + "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">" + now + "</dcterms:modified>"
            + "</cp:coreProperties>";
    }

    private String workbook() {
        StringBuilder xml = new StringBuilder(DECL);
        xml.append("<workbook xmlns=\"").append(MAIN).append("\" xmlns:r=\"").append(RELS).append("\"><sheets>");
        for (int i = 0; i < sheets.size(); i++) {
            xml.append("<sheet name=\"").append(esc(sheets.get(i).name)).append("\" sheetId=\"").append(i + 1)
                .append("\" r:id=\"rId").append(i + 1).append("\"/>");
        }
        return xml.append("</sheets></workbook>").toString();
    }

    private String workbookRels() {
        StringBuilder xml = new StringBuilder(DECL);
        xml.append("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
        for (int i = 1; i <= sheets.size(); i++) {
            xml.append("<Relationship Id=\"rId").append(i).append("\" Type=\"").append(RELS)
                .append("/worksheet\" Target=\"worksheets/sheet").append(i).append(".xml\"/>");
        }
        xml.append("<Relationship Id=\"rId").append(sheets.size() + 1).append("\" Type=\"").append(RELS)
            .append("/styles\" Target=\"styles.xml\"/>");
        return xml.append("</Relationships>").toString();
    }

    // ------------------------------------------------------------ one sheet

    private static String sheetXml(Sheet sheet) {
        int columns = 0;
        int rows = sheet.rows.size();
        for (Row row : sheet.rows) columns = Math.max(columns, row.cells.length);
        if (sheet.widths != null) columns = Math.max(columns, sheet.widths.length);

        StringBuilder xml = new StringBuilder(8192);
        xml.append(DECL).append("<worksheet xmlns=\"").append(MAIN).append("\">");
        xml.append("<dimension ref=\"A1:").append(columns == 0 ? "A1" : colName(columns - 1) + Math.max(1, rows)).append("\"/>");
        if (sheet.freezeRows > 0) {
            xml.append("<sheetViews><sheetView workbookViewId=\"0\"><pane ySplit=\"").append(sheet.freezeRows)
                .append("\" topLeftCell=\"A").append(sheet.freezeRows + 1)
                .append("\" activePane=\"bottomLeft\" state=\"frozen\"/></sheetView></sheetViews>");
        }
        int[] widths = widths(sheet, columns);
        if (columns > 0) {
            xml.append("<cols>");
            for (int i = 0; i < columns; i++) {
                xml.append("<col min=\"").append(i + 1).append("\" max=\"").append(i + 1)
                    .append("\" width=\"").append(widths[i]).append("\" customWidth=\"1\"/>");
            }
            xml.append("</cols>");
        }
        xml.append("<sheetData>");
        for (int r = 0; r < rows; r++) {
            Row row = sheet.rows.get(r);
            xml.append("<row r=\"").append(r + 1).append("\">");
            for (int c = 0; c < row.cells.length; c++) {
                Object value = row.cells[c];
                if (value == null) continue;
                String ref = colName(c) + (r + 1);
                if (value instanceof Number) {
                    int style = row.style == STYLE_NORMAL ? STYLE_NUMBER : row.style;
                    xml.append("<c r=\"").append(ref).append("\" s=\"").append(style).append("\"><v>")
                        .append(number(value)).append("</v></c>");
                } else {
                    xml.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"");
                    // Text right of a header or title keeps that look, for example a date header.
                    if (row.style != STYLE_NORMAL) xml.append(" s=\"").append(row.style).append("\"");
                    xml.append("><is><t xml:space=\"preserve\">").append(esc(text(value))).append("</t></is></c>");
                }
            }
            xml.append("</row>");
        }
        return xml.append("</sheetData></worksheet>").toString();
    }

    /** Widest cell of each column, with room for the header and a little padding. */
    private static int[] widths(Sheet sheet, int columns) {
        int[] widths = new int[columns];
        for (int i = 0; i < columns; i++) {
            int width = 8;
            for (Row row : sheet.rows) {
                // A title row spans the table, so it must not stretch the first column.
                if (row.style == STYLE_TITLE || i >= row.cells.length || row.cells[i] == null) continue;
                width = Math.max(width, Math.min(46, text(row.cells[i]).trim().length() + 2));
            }
            widths[i] = width;
        }
        if (sheet.widths != null) {
            for (int i = 0; i < sheet.widths.length && i < widths.length; i++) widths[i] = Math.max(4, sheet.widths[i]);
        }
        return widths;
    }

    static String text(Object value) {
        return value instanceof Number ? number(value) : String.valueOf(value);
    }

    /** Whole numbers stay whole; minutes keep one decimal, so cells show 12.5 and not 12.500000001. */
    static String number(Object value) {
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.valueOf((long) d);
            return java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        return String.valueOf(((Number) value).longValue());
    }

    /** A1, B1, ... Z1, AA1: Excel names columns in base 26. */
    static String colName(int index) {
        StringBuilder name = new StringBuilder();
        for (int n = index + 1; n > 0; n = (n - 1) / 26) {
            name.insert(0, (char) ('A' + (n - 1) % 26));
        }
        return name.toString();
    }

    /** Escapes text for XML. Control characters Excel would refuse are replaced with a space. */
    static String esc(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                case '"': out.append("&quot;"); break;
                case '\'': out.append("&apos;"); break;
                case '\r': break;
                default:
                    if (c < 0x20 && c != '\n' && c != '\t') out.append(' ');
                    else out.append(c);
            }
        }
        return out.toString();
    }
}
