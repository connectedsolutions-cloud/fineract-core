# SavingsTransactionExport — 130.4.8

Permissioned Table report for the existing Savings → Transactions → Export PDF form. The legacy Pentaho report is unchanged. This package is kept beside Fineract because no separate report catalog checkout was found.

`report.sql` is canonical; run `python3 reports/savings-transaction-export/build.py` to regenerate the tenant migration and development installer. Registration is PostgreSQL, matching the funding snapshot migrations it reads. Deploy via normal tenant Liquibase, never by marking changelog rows or manually updating a live report.

Parameters: `R_accountNo` (native account number, maximum 20 safe characters), `R_startDate` and `R_endDate` (ISO dates, inclusive, start ≤ end). No other `R_` parameter is accepted: caller-supplied hierarchy/user substitution is rejected. Native reporting permission is `READ_SavingsTransactionExport`; office hierarchy is supplied by the authenticated backend context. No role grants are added. Non-savings deposit types are excluded.

Rows are ordered by native date then transaction ID. Native positive amounts are exported unchanged, with their transaction type; they are not interpreted as cash movements. Reversed rows remain visible and explicitly marked. Payment method is native payment detail; source is the stored transaction cashier/bank/GL or internal/no-session decision, never today's product/channel mapping. Original references remain visible. Missing historical details say Not recorded. Export does not create or reverse any financial movement.

PDF: existing `exportPDF=true` Table export, rendered in memory as an A4 landscape transaction table with repeated column headings, account/date/currency columns and row count. All rows in the requested period are exported, regardless of transaction-list hide filters. No running/opening balance is invented. JSON/CSV use the same canonical query. Empty or unauthorized scopes contain no rows. The existing passbook cursor/print workflow and RD/FD screens are unchanged.

130.4.8 completion and results live in [the project HTML](../../docs/project/cashier-routing-explained.html#r130-4-8).
