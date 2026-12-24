package com.orbitals;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class OrderDocuments {
    private OrderDocuments() {}

    static byte[] render(JsonNode order, String kind) throws IOException {
        if (kind.equals("tags")) return tags(order);
        String number = Marketplace.value(order, "number");
        String title = switch (kind) {
            case "estimate" -> "Estimate " + number;
            case "invoice" -> {
                if (!order.has("invoice")) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Final invoice is pending");
                yield "Invoice " + Marketplace.value(order, "invoice");
            }
            case "receipt" -> "Simulated payment receipt";
            case "credit-notes" -> {
                if (order.path("creditNotes").isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No credit notes issued");
                yield "Credit notes";
            }
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown document");
        };
        boolean estimate = kind.equals("estimate");
        List<String> lines = new ArrayList<>();
        lines.add("Order " + number);
        lines.add("Placed " + Marketplace.value(order, "createdAt"));
        lines.add("");
        if (kind.equals("credit-notes")) {
            int index = 1;
            for (JsonNode credit : order.path("creditNotes")) {
                lines.add("Credit " + index++ + "   " + Marketplace.value(credit, "at") + "   " + money(credit.path("amount").asLong()));
            }
            lines.add("");
            lines.add("Total credited   " + money(order.path("refunded").asLong()));
        } else {
            JsonNode items = estimate && order.has("estimatedItems") ? order.path("estimatedItems") : order.path("items");
            for (JsonNode item : items) {
                int quantity = item.path("quantity").asInt();
                lines.add(quantity + " " + Marketplace.value(item, "unit") + "   " + Marketplace.value(item, "name")
                    + "   " + money(quantity * item.path("price").asLong()));
            }
            lines.add("Pickup and return delivery   " + money(Marketplace.DELIVERY));
            long total = order.path(estimate ? "estimate" : "total").asLong();
            lines.add("");
            lines.add("Total   " + money(total));
            if (kind.equals("receipt")) {
                long credited = order.path("refunded").asLong();
                if (credited > 0) lines.add("Refund credit   " + money(credited));
                lines.add("Net simulated charge   " + money(total - credited));
            }
        }
        try (var document = new PDDocument(); var output = new ByteArrayOutputStream()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            var bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
            for (int offset = 0; offset < lines.size(); offset += 29) {
                var page = new PDPage();
                document.addPage(page);
                try (var stream = new PDPageContentStream(document, page)) {
                    stream.beginText();
                    stream.newLineAtOffset(50, 745);
                    stream.setFont(bold, 19);
                    stream.showText(latin(Marketplace.value(order, "shopName")));
                    stream.newLineAtOffset(0, -31);
                    stream.setFont(bold, 15);
                    stream.showText(title);
                    stream.newLineAtOffset(0, -17);
                    stream.setFont(font, 11);
                    for (String line : lines.subList(offset, Math.min(offset + 29, lines.size()))) {
                        stream.newLineAtOffset(0, -19);
                        stream.showText(latin(line));
                    }
                    stream.endText();
                }
            }
            document.save(output);
            return output.toByteArray();
        }
    }

    private static byte[] tags(JsonNode order) throws IOException {
        if (!order.has("invoice")) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Confirm intake before generating tags");
        try (var document = new PDDocument(); var output = new ByteArrayOutputStream()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
            var writer = new QRCodeWriter();
            for (JsonNode item : order.path("items")) {
                String tag = Marketplace.value(item, "tag");
                var matrix = writer.encode(tag, BarcodeFormat.QR_CODE, 144, 144);
                var qr = new BufferedImage(144, 144, BufferedImage.TYPE_BYTE_BINARY);
                for (int y = 0; y < matrix.getHeight(); y++) {
                    for (int x = 0; x < matrix.getWidth(); x++) qr.setRGB(x, y, matrix.get(x, y) ? 0xff000000 : 0xffffffff);
                }
                var page = new PDPage();
                document.addPage(page);
                try (var stream = new PDPageContentStream(document, page)) {
                    stream.drawImage(LosslessFactory.createFromImage(document, qr), 44, 575, 144, 144);
                    stream.beginText();
                    stream.setFont(font, 14);
                    stream.newLineAtOffset(52, 550);
                    stream.showText(tag + "   " + latin(Marketplace.value(item, "name")));
                    stream.endText();
                }
            }
            document.save(output);
            return output.toByteArray();
        } catch (WriterException error) {
            throw new IOException("Could not generate garment tags", error);
        }
    }

    private static String money(long minor) {
        return "USD " + BigDecimal.valueOf(minor, 2).toPlainString();
    }

    private static String latin(String text) {
        String printable = text.replaceAll("[^ -~]", "?");
        return printable.substring(0, Math.min(95, printable.length()));
    }
}
