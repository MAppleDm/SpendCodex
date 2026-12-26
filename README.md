<img src="docs/icon.svg" width="96" alt="SpendCodex app icon">

# SpendCodex

**English** · [Русский](README.ru.md) · [Download APK](https://github.com/MAppleDm/SpendCodex/releases/latest)

An expense journal with DeepSeek text and receipt-photo entry. From the same family as [FatCodex](https://github.com/MAppleDm/FatCodex).

Write **“coffee 4.50, taxi home 12 yesterday”** and send, or photograph a receipt. DeepSeek extracts expenses, chooses
categories and adds useful tags. Validated records save immediately. Swipe a record right to delete it; tap it to edit.
No chat or analytics dashboard.

## Get started

1. Choose your default currency, used when the note does not name one.
2. Tap **Set up DeepSeek** and save your API key. A link to obtain a key is on that screen.
   Text and photo entry need internet and a funded DeepSeek API account.
3. Type naturally and send with the arrow or Enter. Typing alone never sends a request.

Examples: `coffee 4.50`, `taxi 12 yesterday`, `groceries 32.90 EUR`, `lunch 15 #work`, `coffee 4.50, bread 3`.
Tags are optional in your text: DeepSeek adds relevant tags and reuses existing vocabulary.
Unclear amounts, currencies or dates need clarification. An amount absent from the original note cannot be accepted
through the AI confirmation action. When the purpose is uncertain, DeepSeek can suggest a draft for confirmation.
Temporary failures and unrecognized inputs get up to three attempts in total. Each attempt may incur API charges.
Network failures preserve the note for retry.

You can close the app after sending a note or a receipt. If enabled, notifications show progress and the result
without revealing the note or amount. Tap Cancel in the journal to stop recognition. Force-stopping the app or
losing the process interrupts the request and discards unsaved drafts.

Tap the date in the header or a date divider in the journal to open the calendar and jump to a day.
Tap a stored record to edit its comment, photos or details. A swipe right or the Delete action removes the record.
The line that follows can bring it back.

## Expenses only

The header shows today's spending per currency. SpendCodex counts spending, not balances: there are no payment methods,
no default payment method and no card or cash balances.
Previously recorded purchase refunds are shown separately.

Older non-expense records remain intact. Find them under **Search → Type → Previously recorded operations**;
full manual copies retain them. Default search and the main feed show expenses and refunds.
Search combines text, dates, categories, tags and currencies, and can export its results.

## Receipts

**Photograph a receipt**: the camera icon left of the input line → **Camera** or **From gallery** (up to 10 photos; a long
receipt can take several), or share photos to SpendCodex from the gallery. DeepSeek reads each receipt as one purchase:
one record for the total paid, with the shop, the date and time on the receipt, the main category, every line (delivery
and discounts included) in the note and the photos attached. Screenshots of one order, its summary and its list of
items, are one receipt. Photos go to DeepSeek downsized and without metadata.

During review, tap a thumbnail to zoom in or **Show all items** to expand a long receipt. Tap **Enter amount** for a
missing total or **Edit** beside any purchase. **Done** returns to the review with your changes. Back cancels the edit.
**Record** or **Record all** saves the purchases together. Edits stay on the phone and require no further upload.

To attach up to 10 photos to a record, tap the edit icon next to **Receipt photos** and choose **Camera** or **From gallery**.
The phone compresses the attached copies. Tap a thumbnail to zoom. Photo changes apply when you save the record.

## Data and precision

- Amounts are integer minor units with currency-specific precision. Excess decimals are refused, never rounded.
- Currencies are never added together or automatically converted. Unknown times stay unknown.
- Each batch saves atomically; repeated taps cannot duplicate it.
- The original note is retained with `origin=ai`. Categories and tags are editable model classifications.

Each send submits **your typed note including its amounts**, today's date, time zone, default currency,
categories with keywords and existing tag names to DeepSeek. Past records and receipt images are not sent.
The key is encrypted on the device, used for authentication and excluded from exports. Saved records stay on the
phone; there is no device sync.

**Settings → Save logs and history** saves two ZIPs in `Downloads/YYYY-MM-DD/` using the phone's local date.
The `spendcodex-backup-…` archive contains the full, restorable journal with photos. The `spendcodex-logs-…` archive
contains diagnostics. Matching timestamps pair the files, so saving again preserves earlier copies. Android 8 and 9
ask for storage permission on first use. Both files are unencrypted and remain in Downloads after erasing the app's data.

**Settings → Send logs (.zip)** still shares just the diagnostics. SpendCodex keeps up to 10 GiB of local logs,
removing the oldest files first. These include submitted expenses, DeepSeek responses, screen visits, search filter
counts, changed fields, errors and crashes. Search terms, unsent drafts, photos and the API key are excluded from
these events. Only share the archives with someone you trust.

Under **Settings → Data**:

- **Backup**: a manual ZIP containing all records, photos, JSON, CSV, format documentation and checksums.
- **Restore**: validate the copy, preserve current data in a safety copy, then replace the journal atomically.
  Older copies without photos still work.
- **Export for analysis**: an external-AI package, JSON or CSV, with period and note controls. Analysis exports include
  photo metadata; image bytes are included only in full copies.

The format is documented in [docs/export/format.md](docs/export/format.md). RU/EN, biometric/PIN lock and GitHub updates
are included, and two looks under **Settings → Theme**: black & white or avocado 🥑 (adapted from the Avocado themes for KDE Plasma and Omarchy), both following the phone's light/dark mode.

## Build

Android 8.0+, Kotlin/Compose/Room. Build with JDK 17+ and Android SDK 37:

```bash
cd android
./gradlew assembleRelease
```

See [docs/development.md](docs/development.md) for tests and signing. Without a custom keystore the APK uses the existing
debug signing key. Automated checks use a stand-in DeepSeek server, not a live key or a physical phone.

MIT, see [LICENSE](LICENSE).
