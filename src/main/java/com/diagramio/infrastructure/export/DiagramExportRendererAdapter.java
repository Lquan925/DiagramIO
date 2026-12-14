package com.diagramio.infrastructure.export;

import com.diagramio.domain.exception.ExportRenderException;
import com.diagramio.domain.export.ExportContent;
import com.diagramio.domain.export.ExportFormat;
import com.diagramio.domain.export.ExportRenderer;
import com.diagramio.domain.export.ExportSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Adapter Anti-Corruption Layer chuyển {@link ExportSnapshot} thành JSON, SVG hoặc PNG thuần Java
 * (không phụ thuộc native font/X11 trong container tối giản).
 */
public class DiagramExportRendererAdapter implements ExportRenderer {

    static final int MAX_OUTPUT_BYTES = 10 * 1024 * 1024;
    private static final int CANVAS_PADDING = 40;
    private static final int HEADER_HEIGHT = 48;
    private static final int DEFAULT_NODE_W = 160;
    private static final int DEFAULT_NODE_H = 60;
    private static final int MAX_CANVAS_W = 1600;
    private static final int MAX_CANVAS_H = 1200;

    private final ObjectMapper objectMapper;

    public DiagramExportRendererAdapter(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    @Override
    public ExportContent render(ExportSnapshot snapshot, ExportFormat format) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(format, "format");
        try {
            byte[] bytes = switch (format) {
                case JSON -> renderJson(snapshot);
                case SVG -> renderSvg(snapshot);
                case PNG -> renderPng(snapshot);
            };
            if (bytes.length > MAX_OUTPUT_BYTES) {
                throw new ExportRenderException("Rendered artifact exceeds maximum allowed size");
            }
            return new ExportContent(bytes, format.contentType());
        } catch (ExportRenderException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ExportRenderException("Failed to render diagram export");
        }
    }

    private byte[] renderJson(ExportSnapshot snapshot) throws IOException {
        JsonNode dataNode = objectMapper.readTree(snapshot.data().json());
        ObjectNode root = objectMapper.createObjectNode();
        root.put("diagramId", snapshot.diagramId().toString());
        root.put("title", snapshot.title());
        root.put("version", snapshot.diagramVersion());
        root.put("capturedAt", snapshot.capturedAt().toString());
        root.set("data", dataNode);
        return objectMapper.writeValueAsBytes(root);
    }

    private byte[] renderSvg(ExportSnapshot snapshot) throws IOException {
        Scene scene = parseScene(snapshot);
        StringBuilder svg = new StringBuilder(1024);
        svg.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(scene.width())
                .append("\" height=\"").append(scene.height())
                .append("\" viewBox=\"0 0 ").append(scene.width()).append(' ').append(scene.height()).append("\">\n");
        svg.append("  <defs><marker id=\"arrow\" viewBox=\"0 0 10 10\" refX=\"9\" refY=\"5\" ")
                .append("markerWidth=\"6\" markerHeight=\"6\" orient=\"auto-start-reverse\">")
                .append("<path d=\"M 0 1 L 10 5 L 0 9 z\" fill=\"#475569\"/></marker></defs>\n");
        svg.append("  <rect width=\"100%\" height=\"100%\" fill=\"#f8fafc\"/>\n");
        svg.append("  <text x=\"24\" y=\"34\" font-family=\"sans-serif\" font-size=\"18\" font-weight=\"bold\" fill=\"#0f172a\">")
                .append(escapeXml(scene.header()))
                .append("</text>\n");

        for (EdgeShape edge : scene.edges()) {
            svg.append("  <line x1=\"").append(edge.x1()).append("\" y1=\"").append(edge.y1())
                    .append("\" x2=\"").append(edge.x2()).append("\" y2=\"").append(edge.y2())
                    .append("\" stroke=\"#475569\" stroke-width=\"2\" marker-end=\"url(#arrow)\"/>\n");
        }
        for (NodeShape node : scene.nodes()) {
            svg.append("  <rect x=\"").append(node.x()).append("\" y=\"").append(node.y())
                    .append("\" width=\"").append(node.w()).append("\" height=\"").append(node.h())
                    .append("\" rx=\"8\" fill=\"#ffffff\" stroke=\"#2563eb\" stroke-width=\"2\"/>\n");
            int tx = node.x() + node.w() / 2;
            int ty = node.y() + node.h() / 2 + 5;
            svg.append("  <text x=\"").append(tx).append("\" y=\"").append(ty)
                    .append("\" text-anchor=\"middle\" font-family=\"sans-serif\" font-size=\"13\" fill=\"#1e293b\">")
                    .append(escapeXml(node.label()))
                    .append("</text>\n");
        }
        svg.append("</svg>\n");
        return svg.toString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] renderPng(ExportSnapshot snapshot) throws IOException {
        Scene scene = parseScene(snapshot);
        int width = Math.min(scene.width(), MAX_CANVAS_W);
        int height = Math.min(scene.height(), MAX_CANVAS_H);
        PixelCanvas canvas = new PixelCanvas(width, height, 0xF8FAFC);

        drawText(canvas, 24, 18, scene.header(), 0x0F172A, 2);
        for (EdgeShape edge : scene.edges()) {
            canvas.drawLine(edge.x1(), edge.y1(), edge.x2(), edge.y2(), 0x475569);
        }
        for (NodeShape node : scene.nodes()) {
            canvas.fillRect(node.x(), node.y(), node.w(), node.h(), 0xFFFFFF);
            canvas.strokeRect(node.x(), node.y(), node.w(), node.h(), 2, 0x2563EB);
            String label = truncate(node.label(), Math.max(4, (node.w() - 16) / 6));
            int textX = node.x() + Math.max(8, (node.w() - label.length() * 6) / 2);
            int textY = node.y() + Math.max(8, (node.h() - 7) / 2);
            drawText(canvas, textX, textY, label, 0x1E293B, 1);
        }
        return canvas.encodePng();
    }

    private Scene parseScene(ExportSnapshot snapshot) throws IOException {
        JsonNode root = objectMapper.readTree(snapshot.data().json());
        JsonNode nodesNode = root.path("nodes");
        JsonNode edgesNode = root.path("edges");

        List<NodeShape> nodes = new ArrayList<>();
        Map<String, NodeShape> byId = new LinkedHashMap<>();
        int maxX = 480;
        int maxY = 240;

        int index = 0;
        int columns = Math.max(1, Math.min(4, (int) Math.ceil(Math.sqrt(Math.max(1, nodesNode.size())))));
        for (JsonNode n : nodesNode) {
            String id = textOf(n, "id", "node-" + (index + 1));
            String label = textOf(n, "label", textOf(n, "name", textOf(n, "title", id)));
            int w = clampInt(n.path("width").isNumber() ? n.path("width").asInt() : DEFAULT_NODE_W, 80, 320);
            int h = clampInt(n.path("height").isNumber() ? n.path("height").asInt() : DEFAULT_NODE_H, 40, 180);
            int col = index % columns;
            int row = index / columns;
            int defaultX = CANVAS_PADDING + col * (DEFAULT_NODE_W + 48);
            int defaultY = CANVAS_PADDING + HEADER_HEIGHT + row * (DEFAULT_NODE_H + 40);
            int x = n.path("x").isNumber() ? clampInt(n.path("x").asInt(), 16, MAX_CANVAS_W - w - 16) : defaultX;
            int y = n.path("y").isNumber()
                    ? clampInt(n.path("y").asInt() + HEADER_HEIGHT, HEADER_HEIGHT, MAX_CANVAS_H - h - 16)
                    : defaultY;
            NodeShape shape = new NodeShape(id, truncate(label, 40), x, y, w, h);
            nodes.add(shape);
            byId.put(id, shape);
            maxX = Math.max(maxX, x + w + CANVAS_PADDING);
            maxY = Math.max(maxY, y + h + CANVAS_PADDING);
            index++;
        }

        List<EdgeShape> edges = new ArrayList<>();
        for (JsonNode e : edgesNode) {
            String source = textOf(e, "source", textOf(e, "from", ""));
            String target = textOf(e, "target", textOf(e, "to", ""));
            NodeShape from = byId.get(source);
            NodeShape to = byId.get(target);
            if (from != null && to != null) {
                edges.add(new EdgeShape(
                        from.x() + from.w() / 2, from.y() + from.h() / 2,
                        to.x() + to.w() / 2, to.y() + to.h() / 2));
            }
        }

        String title = snapshot.title().isBlank() ? "Diagram" : truncate(snapshot.title(), 60);
        String header = title + " (v" + snapshot.diagramVersion() + ")";
        return new Scene(header, Math.min(maxX, MAX_CANVAS_W), Math.min(maxY, MAX_CANVAS_H), nodes, edges);
    }

    private static String textOf(JsonNode node, String field, String fallback) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : fallback;
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String truncate(String value, int maxLen) {
        return value.length() <= maxLen ? value : value.substring(0, Math.max(1, maxLen - 1)) + "~";
    }

    private static String escapeXml(String input) {
        StringBuilder out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> {
                    if (c >= 0x20 || c == '\t' || c == '\n' || c == '\r') {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private record NodeShape(String id, String label, int x, int y, int w, int h) {}

    private record EdgeShape(int x1, int y1, int x2, int y2) {}

    private record Scene(String header, int width, int height, List<NodeShape> nodes, List<EdgeShape> edges) {}

    private static void drawText(PixelCanvas canvas, int startX, int startY, String text, int color, int scale) {
        String upper = text.toUpperCase(Locale.ROOT);
        int cursorX = startX;
        for (int i = 0; i < upper.length(); i++) {
            byte[] glyph = glyphFor(upper.charAt(i));
            for (int row = 0; row < 7; row++) {
                int bits = glyph[row] & 0x1F;
                for (int col = 0; col < 5; col++) {
                    if ((bits & (1 << (4 - col))) != 0) {
                        canvas.fillRect(cursorX + col * scale, startY + row * scale, scale, scale, color);
                    }
                }
            }
            cursorX += 6 * scale;
        }
    }

    private static byte[] glyphFor(char c) {
        return switch (c) {
            case 'A' -> new byte[]{0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11};
            case 'B' -> new byte[]{0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E};
            case 'C' -> new byte[]{0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E};
            case 'D' -> new byte[]{0x1E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x1E};
            case 'E' -> new byte[]{0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F};
            case 'F' -> new byte[]{0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10};
            case 'G' -> new byte[]{0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F};
            case 'H' -> new byte[]{0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11};
            case 'I' -> new byte[]{0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E};
            case 'J' -> new byte[]{0x07, 0x02, 0x02, 0x02, 0x12, 0x12, 0x0C};
            case 'K' -> new byte[]{0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11};
            case 'L' -> new byte[]{0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F};
            case 'M' -> new byte[]{0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11};
            case 'N' -> new byte[]{0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11};
            case 'O' -> new byte[]{0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E};
            case 'P' -> new byte[]{0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10};
            case 'Q' -> new byte[]{0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D};
            case 'R' -> new byte[]{0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11};
            case 'S' -> new byte[]{0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E};
            case 'T' -> new byte[]{0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04};
            case 'U' -> new byte[]{0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E};
            case 'V' -> new byte[]{0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04};
            case 'W' -> new byte[]{0x11, 0x11, 0x11, 0x15, 0x15, 0x1B, 0x11};
            case 'X' -> new byte[]{0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11};
            case 'Y' -> new byte[]{0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04};
            case 'Z' -> new byte[]{0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F};
            case '0' -> new byte[]{0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E};
            case '1' -> new byte[]{0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E};
            case '2' -> new byte[]{0x0E, 0x11, 0x01, 0x06, 0x08, 0x10, 0x1F};
            case '3' -> new byte[]{0x1E, 0x01, 0x01, 0x0E, 0x01, 0x01, 0x1E};
            case '4' -> new byte[]{0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02};
            case '5' -> new byte[]{0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E};
            case '6' -> new byte[]{0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E};
            case '7' -> new byte[]{0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08};
            case '8' -> new byte[]{0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E};
            case '9' -> new byte[]{0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C};
            case '-' -> new byte[]{0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00};
            case '_' -> new byte[]{0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F};
            case '.' -> new byte[]{0x00, 0x00, 0x00, 0x00, 0x00, 0x0C, 0x0C};
            case ':' -> new byte[]{0x00, 0x0C, 0x0C, 0x00, 0x0C, 0x0C, 0x00};
            case '(' -> new byte[]{0x02, 0x04, 0x08, 0x08, 0x08, 0x04, 0x02};
            case ')' -> new byte[]{0x08, 0x04, 0x02, 0x02, 0x02, 0x04, 0x08};
            case '/' -> new byte[]{0x01, 0x02, 0x02, 0x04, 0x08, 0x08, 0x10};
            case '~' -> new byte[]{0x00, 0x00, 0x08, 0x15, 0x02, 0x00, 0x00};
            case ' ' -> new byte[]{0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
            default -> new byte[]{0x1F, 0x11, 0x11, 0x11, 0x11, 0x11, 0x1F};
        };
    }

    /** Rasterizer RGB và bộ đóng gói PNG tối giản chuẩn IHDR/IDAT/IEND không cần java.awt. */
    private static final class PixelCanvas {
        private static final byte[] PNG_SIG = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
        private final int width;
        private final int height;
        private final byte[] rgb;

        PixelCanvas(int width, int height, int bgColor) {
            this.width = width;
            this.height = height;
            this.rgb = new byte[width * height * 3];
            byte r = (byte) ((bgColor >> 16) & 0xFF);
            byte g = (byte) ((bgColor >> 8) & 0xFF);
            byte b = (byte) (bgColor & 0xFF);
            for (int i = 0; i < rgb.length; i += 3) {
                rgb[i] = r;
                rgb[i + 1] = g;
                rgb[i + 2] = b;
            }
        }

        void setPixel(int x, int y, int color) {
            if (x < 0 || x >= width || y < 0 || y >= height) {
                return;
            }
            int idx = (y * width + x) * 3;
            rgb[idx] = (byte) ((color >> 16) & 0xFF);
            rgb[idx + 1] = (byte) ((color >> 8) & 0xFF);
            rgb[idx + 2] = (byte) (color & 0xFF);
        }

        void fillRect(int x, int y, int w, int h, int color) {
            for (int py = y; py < y + h; py++) {
                for (int px = x; px < x + w; px++) {
                    setPixel(px, py, color);
                }
            }
        }

        void strokeRect(int x, int y, int w, int h, int thickness, int color) {
            fillRect(x, y, w, thickness, color);
            fillRect(x, y + h - thickness, w, thickness, color);
            fillRect(x, y, thickness, h, color);
            fillRect(x + w - thickness, y, thickness, h, color);
        }

        void drawLine(int x1, int y1, int x2, int y2, int color) {
            int dx = Math.abs(x2 - x1);
            int dy = Math.abs(y2 - y1);
            int sx = x1 < x2 ? 1 : -1;
            int sy = y1 < y2 ? 1 : -1;
            int err = dx - dy;
            while (true) {
                fillRect(x1, y1, 2, 2, color);
                if (x1 == x2 && y1 == y2) {
                    break;
                }
                int e2 = 2 * err;
                if (e2 > -dy) {
                    err -= dy;
                    x1 += sx;
                }
                if (e2 < dx) {
                    err += dx;
                    y1 += sy;
                }
            }
        }

        byte[] encodePng() throws IOException {
            ByteArrayOutputStream rawScanlines = new ByteArrayOutputStream(height * (width * 3 + 1));
            for (int y = 0; y < height; y++) {
                rawScanlines.write(0); // filter type None
                rawScanlines.write(rgb, y * width * 3, width * 3);
            }
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            Deflater deflater = new Deflater(Deflater.BEST_SPEED);
            try (DeflaterOutputStream dos = new DeflaterOutputStream(compressed, deflater)) {
                dos.write(rawScanlines.toByteArray());
            } finally {
                deflater.end();
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(PNG_SIG);
            ByteArrayOutputStream ihdr = new ByteArrayOutputStream(13);
            DataOutputStream ihdrOut = new DataOutputStream(ihdr);
            ihdrOut.writeInt(width);
            ihdrOut.writeInt(height);
            ihdrOut.writeByte(8); // bit depth
            ihdrOut.writeByte(2); // color type RGB
            ihdrOut.writeByte(0); // compression
            ihdrOut.writeByte(0); // filter
            ihdrOut.writeByte(0); // interlace
            writeChunk(out, "IHDR", ihdr.toByteArray());
            writeChunk(out, "IDAT", compressed.toByteArray());
            writeChunk(out, "IEND", new byte[0]);
            return out.toByteArray();
        }

        private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
            DataOutputStream dos = new DataOutputStream(out);
            byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
            dos.writeInt(data.length);
            dos.write(typeBytes);
            dos.write(data);
            CRC32 crc = new CRC32();
            crc.update(typeBytes);
            crc.update(data);
            dos.writeInt((int) crc.getValue());
        }
    }
}
