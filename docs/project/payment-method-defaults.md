# Configurable payment-method defaults

Implemented December 4, 2026, following the decision to resolve missing payment details through configuration. Interest, fees, waivers and reinvestment remain eligible for deliberately configured cash methods. Event names alone do not prohibit cash treatment.

## Configuration and inheritance

Tenant defaults are editable in **Organization → Payment Types → Payment method defaults**. Savings, fixed-deposit and recurring-deposit product detail screens expose operation overrides. Each row shows the effective method, cash/noncash classification and inherited/override status. Operators can filter by operation, translated label, method, ID or inheritance. Resetting a product row to **Use tenant default** restores live inheritance. English and Spanish labels are supplied.

The tenant owns twelve defaults: external receipt/payment, deposit/opening funding, withdrawal/settlement, interest posting, withdrawal fee, annual fee, waiver, paid charge, overdraft interest, reinvestment, client waiver and internal transfer. Products expose the ten applicable account operations; external loan/client receipts and client waivers remain tenant-owned.

Future native transactions resolve methods in this order:

1. Preserve an explicitly supplied method, or the original method on an adjustment/replay.
2. Use the product's operation override where applicable.
3. Use the tenant's operation default.
4. Fail with a configuration error if none resolves; do not silently create another blank or select the first dropdown option.

The resolved detail is stored on the transaction. Later configuration changes affect future events and do not rewrite the method recorded on existing transactions. Existing account/check/routing/receipt/bank details survive an adjustment when the method is unchanged and the field is omitted. Explicit changes remain authoritative.

Source-exact accounting migration runs retain their supplied instruments, including historical absence; scoped suppression is restored even if an import fails. Historical ambiguous blanks are not backfilled.

## Covered transaction paths

Generated savings/FD/RD interest, overdraft interest, fees, charges and waivers resolve their configured method. External deposits, withdrawals, opening funding and balance settlement use the product's applicable default. Internal account transfers and reinvestment use their own operations, including automatic FD maturity and principal-only renewal. Simulated maturity calculations do not require a persisted payment detail.

Loan disbursal retains its existing configured disbursal method. Repayment, recovery, external refunds and client fee collection receive tenant external defaults when omitted. Client waivers use their separate default. Book-only loan commands and account transfers use internal methods rather than accidentally borrowing an external deposit/withdrawal default.

Fifteen mapped transaction forms now display a populated required method selector, including previously absent client-fee, loan credit-balance-refund and FD closure selectors. Savings/RD adjustment forms load the original instrument and receipt fields. Closure destination selects withdrawal, reinvestment or configuration-owned internal-transfer behavior. Existing loan disbursal configuration remains authoritative. Lookup failures are visible and retryable; a user's explicit nonblank selection is retained.

## API and migration

`GET /v1/paymenttypedefaults` returns tenant defaults; `productId` returns product-effective defaults and inheritance, and `accountId` resolves the account's product. `GET /v1/paymenttypedefaults/methods` supplies permitted financial forms with payment options without requiring settings-administration permission. `PUT` accepts an operation and method ID; product `null` resets inheritance. Tenant defaults cannot be cleared. Unknown operations, nonexistent methods and methods without a cash/noncash classification are rejected. Existing payment-type or corresponding product-update permissions govern writes; account lookup checks the account-type read permission.

The definitive schema and seed source is [tenant migration 0458](../../fineract-provider/src/main/resources/db/changelog/tenant/parts/0458_payment_defaults.xml), included in the ordinary tenant changelog. It creates tenant defaults and product override storage and links all savings-family products to the default profile. Canonical methods are resolved by stable codes `CREDESAL_DEFAULT_CASH` and `CREDESAL_INTERNAL_ENTRY`; existing payment methods and flags are untouched. External/deposit/withdrawal seed as cash; the other operations seed as internal noncash for this installation. These seeds remain editable.

Normal tenant startup applies the migration to each registered tenant. Both registered local tenants, `default` and `sandbox`, have one application of 0458, twelve nonblank valid defaults and no unprofiled products. Unregistered carry-forward archive databases were excluded. No production migration or historical transaction update was performed.

## Verification and remaining scope

Verification completed on December 4, 2026:

- 36 focused backend tests passed, including generated methods, configurable cash directions, manual/automatic reinvestment, receipt preservation, validator fallback, source-exact suppression and existing native-loan session guards.
- 23 frontend tests passed; scoped ESLint, Angular compilation, formatting and feature diff checks passed. Angular reported one existing unrelated unused-import warning in LoansViewComponent.
- 21 live synthetic local-sandbox API/financial cases passed: product inheritance and override/reset, tenant isolation and restoration, permissions and invalid settings, default deposit/withdrawal, explicit noncash behavior, generated noncash and deliberately cash-configured interest, unchanged prior methods, receipt preservation and adjustment net difference. Native GL was balanced for the tested financial postings. Temporary users were disabled and synthetic product/tenant overrides restored.
- Three rendered UI checks passed: translated tenant settings and filtering, product override save/reset, and a populated savings deposit selector. Screenshots were inspected. No financial form was submitted by the browser.
- Both registered local tenants independently passed the migration/reference checks described above. A managed JPA update/flush/reread probe passed and rolled back its temporary setting change.

The live cash-interest harness initially selected the last inserted older-period record instead of the latest posting date. The retained failed attempt is followed by corrected business-date assertions and a passing fresh cohort. Earlier setup/ORM/validator failures remain archived rather than being erased. No production or real customer financial operations were submitted.

This work resolves payment-method data and classification. The broader [cashier movement coverage audit](cashier-money-movement-coverage-audit.md) still owns additional savings/FD/RD/client session routing, delegated-confirmation attribution, frozen no-session decisions and reversal custody. A configured cash method does not itself prove an explicit session handover: legacy creator inference can include a savings event while close audit reports missing explicit ownership. Current focused routing and its financial acceptance are tracked separately in the [cashier session routing flow contract](cashier-session-routing-checklist.md). That contract also clarifies that internal transfer/reinvestment markers prevent a new external handover, and disbursal-settled client fees are accounting-only; a method default alone does not establish physical custody.

Commit and PR delivery are recorded in the project tracker. Durable work reference: `cashier-payment-method-defaults` (work 31); broader routing remains work 30. The original proposal and unapplied XML draft are archived in the local project evidence history; the versioned tenant migration is the sole schema source of truth.
