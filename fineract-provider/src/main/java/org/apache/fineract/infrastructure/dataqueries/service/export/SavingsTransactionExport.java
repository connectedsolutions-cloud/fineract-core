/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.infrastructure.dataqueries.service.export;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.dataqueries.data.GenericResultsetData;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.openpdf.text.Document;
import org.openpdf.text.Font;
import org.openpdf.text.PageSize;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Phrase;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfWriter;

/** 130.4.8: one native, permissioned query for Table data and an in-memory PDF. */
public final class SavingsTransactionExport {

    public static final String REPORT_NAME = "SavingsTransactionExport";
    private static final Set<String> PARAMETERS = Set.of("${accountNo}", "${startDate}", "${endDate}");

    private SavingsTransactionExport() {}

    public static void validate(Map<String, String> parameters) {
        try {
            if (!parameters.keySet().equals(PARAMETERS) || !parameters.get("${accountNo}").matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,19}")) {
                throw new IllegalArgumentException();
            }
            String from = parameters.get("${startDate}");
            String to = parameters.get("${endDate}");
            if (!from.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || !to.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                    || LocalDate.parse(from).isAfter(LocalDate.parse(to))) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException | NullPointerException | DateTimeParseException e) {
            throw new GeneralPlatformDomainRuleException("error.msg.savings.export.parameters.invalid",
                    "Provide accountNo and an inclusive ISO startDate/endDate range; no additional report parameters are allowed.");
        }
    }

    public static byte[] pdf(GenericResultsetData result, Map<String, String> parameters) {
        validate(parameters);
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            Document document = new Document(PageSize.A4.rotate(), 24, 24, 24, 24);
            PdfWriter.getInstance(document, output);
            document.open();
            document.add(new Paragraph("Savings transactions", new Font(Font.HELVETICA, 14, Font.BOLD)));
            document.add(new Paragraph("Account " + parameters.get("${accountNo}") + " | " + parameters.get("${startDate}") + " to "
                    + parameters.get("${endDate}") + " (inclusive)", new Font(Font.HELVETICA, 10)));
            document.add(new Paragraph("All transactions, including reversed entries. Amounts are native transaction amounts.",
                    new Font(Font.HELVETICA, 9)));
            PdfPTable table = new PdfPTable(new float[] { 1.1f, .8f, 1.05f, 1.6f, 1f, .65f, 1.3f, 1.8f, .9f, 1.5f });
            table.setWidthPercentage(100);
            table.setSpacingBefore(12);
            table.setHeaderRows(1);
            table.setSplitLate(false);
            Font font = new Font(Font.HELVETICA, 8);
            for (var header : result.getColumnHeaders()) {
                PdfPCell cell = new PdfPCell(new Phrase(header.getColumnName(), new Font(Font.HELVETICA, 8, Font.BOLD)));
                cell.setPadding(4);
                table.addCell(cell);
            }
            for (var row : result.getData()) {
                for (int i = 0; i < row.getRow().size(); i++) {
                    Object value = row.getRow().get(i);
                    String text = value == null ? "" : value.toString();
                    if (i == 3 && !text.isEmpty()) {
                        text = SavingsAccountTransactionType.fromInt(Integer.valueOf(text)).name().replace('_', ' ');
                    }
                    PdfPCell cell = new PdfPCell(new Phrase(text, font));
                    cell.setPadding(4);
                    table.addCell(cell);
                }
            }
            document.add(table);
            document.add(new Paragraph(
                    "Transactions: " + result.getData().size()
                            + (result.getData().isEmpty() ? " — No transactions in the selected accessible account/date range." : ""),
                    new Font(Font.HELVETICA, 9)));
            document.close();
            return output.toByteArray();
        } catch (java.io.IOException | org.openpdf.text.DocumentException e) {
            throw new IllegalStateException("Unable to generate savings transaction PDF", e);
        }
    }
}
