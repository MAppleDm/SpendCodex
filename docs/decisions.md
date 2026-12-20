# Decisions

The person's clarifications override the [original AI-generated brief](brief.ru.md). The current product direction is
AI-first expense capture (0.3), from typed notes and, since 0.4.0, receipt photos read by DeepSeek, with manual export/restore
and a form for correcting drafts and saved expenses.

## The rule: spending, not balances

SpendCodex counts **what was spent**. It is not bookkeeping of money on cards, in cash or in bank accounts, so nothing
that only makes sense for balances belongs in it: no payment methods, no default payment method, no balances, transfers,
adjustments or opening amounts. The author asked for this directly ("тут не учёт баланса, а учёт расходов", 0.3.2) after
seeing "Способы оплаты" and "Оплата по умолчанию" in the settings. A new feature that asks "paid how?" or "from which
account?" goes against this rule.

- Since 0.3.2 there is no payment method anywhere: not in settings, the form, search, export choices, journal rows or the
  DeepSeek request and answer. Account names are not searched either.
- The stored format still has one account per record (Room schema and JSON format 2), so new journals get one unseen
  account ("Расходы"/"Spending") and every new record is booked to the default one. If none is active, the default is
  unarchived, or one is made, so a record can always be saved. Repeating or refunding a purchase of an archived account
  uses the default one.
- Older journals keep their accounts and every record's link to them, untouched; backups still carry them. Only old
  transfers and adjustments, which are about accounts by nature, still name theirs in the form and in search results.

## Product and the FatCodex reference

- Android: Kotlin, Compose, Room, Hilt; `app`, `core-ui`, `data` modules, matching FatCodex's engineering approach.
- One journal, a bottom text input, monochrome Inter typography, thin rules and orange timestamps. FatCodex was read
  as a reference and is not modified. RU/EN, biometric lock, GitHub update verification and export-for-analysis are retained.
- Every explicit send goes to DeepSeek using the user's key. There is no local-parser fallback, chat or financial advice.
  DeepSeek extracts expenses, picks an existing expense category and adds useful tags, reusing existing tag names.
- Validated ordinary batches save immediately, with no "undo" line: the new rows are the confirmation (0.3.4, the author
  found the line under every new record awkward). A record is deleted by swiping it right in the journal (also a TalkBack
  action); a deletion, by swipe or on the record page, offers "bring back" for a few seconds. Unknown references require review. Invalid amounts, currencies,
  dates, tags or an amount absent from the note block the AI save action. Income/transfer/balance intent is refused.
- The expense form opens from a saved record or a draft under review. It also handles receipt attachments.
- The main feed and default search contain expenses and purchase refunds. No new income/transfer/adjustment picker,
  income category creation, opening balance entry or reconciliation UI exists. There are no payment methods (see above).
- Previously stored non-expense types remain editable and searchable through explicit legacy type filters. JSON data,
  links, opening amounts and old settings are preserved; updating never deletes or reinterprets existing records.

## DeepSeek boundary

- A forced `record_operations` function returns one complete batch (up to 50 expenses), or an explicit clarification status.
  An invalid item refuses the whole batch; malformed/duplicate/truncated answers are refused rather than partially saved.
- The request contains the submitted note, date, time zone, language, default currency, expense-category paths/keywords
  and existing tag names. No history, payment methods or opening balances are included, and the answer has no
  payment-method field: how something was paid is never recorded.
- Everything uses `deepseek-flash` (the author asked for Flash for everything). DeepSeek serves that name with its newest
  Flash model, which accepts images (October 2026: V4.1-Flash-1017); no separate vision model is used.
- The key is AES-GCM encrypted with Android Keystore, used for API authentication, excluded from exports and Android backup.
  A saved key is enough to use primary input; the old `ai_enabled` setting survives only for export/restore compatibility.
- Typing alone never calls the API. A synchronous busy guard prevents concurrent sends. Editing or cancelling cancels the
  HTTP request. Stable IDs derived from a batch UUID keep retries and repeated confirmations idempotent. Saving freezes
  input briefly so the text cannot be cleared underneath a newer note. Failures retain the note and offer retry when possible.
- `origin=ai` and `input_text` preserve provenance. Export instructions identify categories and tags as classifications,
  so downstream models do not treat generated labels as independently confirmed financial facts.
- Processing input needs a network connection. Stored history, manual entry, photo handling and export/restore remain usable
  offline. No backend, cloud journal or device sync was introduced: the requested AI-first change concerns input.

## Receipt photos read by DeepSeek (0.4.0; one record per receipt since 0.4.1)

- The author asked for receipts first: the camera icon left of the line offers Camera or From gallery (up to 10 photos);
  photos shared to the app from the gallery take the same way. Only photos the person explicitly sends are uploaded.
- **One receipt is one purchase, one record** (since 0.4.1). In 0.4.0 the author chose one record per expense category,
  but a delivery order on two screenshots then came out as four records, one of them its discount with a minus, with
  amounts the model had added up wrongly; "хоть это и одна покупка, чек на непонятно что раскладывается". Asked again,
  the author chose one record per receipt.
- A forced `record_receipts` function returns receipts, each with the numbers of the photos it is on (a long receipt, or an
  order's summary and its list of items, can take several), payee, date, time, currency, the **printed total** (the amount
  paid, after discounts, with delivery), the category most of the money went to, a description, every line as printed
  (delivery, packaging, discounts and promo codes as lines of their own) and tags. Several receipts only for separate
  purchases. The record: the total as the amount, the lines as the note, copies of the receipt's photos.
- The model copies the total and never adds anything up, so there is nothing to fail to add up. A receipt without a total
  (or with one of zero or less, which is never sign-flipped) comes back without an amount and cannot be recorded until the
  person gives it ("edit" opens the form with the photos); it and a photo no receipt came from are reported above the
  result. Records from 0.4.0 split by category stay as they are. Unlike a typed line, a receipt is **always shown for a
  check** and recorded only by "record" (the author's choice). Malformed answers (wrong photo numbers, non-string items, the line's function) refuse the whole answer.
- Each receipt can be corrected in the expense form. Done returns that draft and its attachments to the same review.
  Back leaves the original draft intact. Only the final Record action saves the batch, including the photos, atomically.
  Review and editing show one item per line. An untouched note keeps its original separators.
- Statuses `unreadable`, `not_a_purchase` and `unsupported` (refund receipts, income) are explained without creating a draft.
  Typing in the line while photos are read leaves both alone. The line is kept afterwards.
- Photos are compressed and stripped of EXIF as before; DeepSeek gets a copy downsized to about 1.69 MP, the size it would
  scale to itself, so uploads stay small and text is not scaled twice. Photo calls get longer HTTP timeouts.
- Not verified against the live API in automated tests (no user key is used); the request shape follows the official
  vision guide (`image_url` with a base64 data URL in the user message).

## Logs and paired exports

- `AppLog` writes daily files in private `files/logs`, rotates them at 8 MiB and retains up to 10 GiB, oldest out first.
  Lines are mirrored to logcat. Uncaught exceptions are written before the app ends.
- `Usage` events identify a foreground session and record screen intervals, the visible dates on entry and after a
  scroll, calendar navigation, line starts and clears, search result counts and filters. A batch ID links recognition,
  retries and confirmation. Draft IDs link model results to individual reviews and saved records. Field names and
  note change types describe edits without collecting keystrokes or search terms. An open screen alone cannot
  tell us what the person read.
- **Settings → Save logs and history** writes a restorable backup and a separate diagnostics ZIP to the same local
  `Downloads/YYYY-MM-DD/` folder. Each pair shares one timestamp. MediaStore keeps both files pending until complete.
  On Android 8–9 only, the app requests write access and stages temporary files in that folder. Failures trigger cleanup
  of the current pair. The backup reminder changes only on success. Exports remain outside the app after a reset.
- Log packing snapshots file lengths on the writer thread and streams that prefix in 64 KiB chunks on an IO thread.
  The ZIP can grow independently of the size limit on restorable journal backups.
- Diagnostics also cover startup, shares, submitted text, DeepSeek responses and timings, review and save results,
  deletions, photo failures, exports, restores, updates and stack traces.
- **Settings → Send logs (.zip)** shares the diagnostic archive separately. It includes `device.txt` (app and OS
  versions, device, locale, zone and settings) and `logcat.txt` (the app's logcat). The API key is excluded and
  key-shaped strings are masked. Android backups exclude internal log files and “Erase everything” clears them.

## Money and time

- Spending is shown without a minus sign (since 0.3.4): in the journal, the day's total, search totals and messages an
  expense is "450 ₽", not "−450 ₽", since nothing is being taken from a balance. Refunds and old income keep their "+".
- `Long` minor units, ISO 4217 exponents, exact decimal-string parsing. Excess precision is refused instead of rounded;
  currencies are kept separate. The maximum per-operation amount is 10^15 minor units.
- The schema retains older account amounts and transfer fields for lossless compatibility. Balance computation is not used
  by screens or exports. Legacy CSV balance columns remain present and empty to avoid changing existing column layouts.
- `date` is the person's local day; `time` is a minute or null when unknown. A past day without time stays unknown.
  `created_at` and `updated_at` are UTC milliseconds. Order is date, time, creation time, ID.

## Storage and search

- Room foreign keys protect referenced accounts/categories/tags; archiving preserves old records. Inserts use IGNORE on
  stable IDs; edits use upserts without REPLACE/cascade deletion. Unchanged edits preserve their timestamps.
- Expense batches save atomically. The schema remains version 2, so existing installs need no destructive migration.
- Search uses normalised text, escaped LIKE patterns and bound filters; all words must match. Pages load 200 records.
  Pending filter changes do not expose stale results or exports from a different selection.

## Receipt photos and manual copies

- System photo picker plus external camera via a narrow FileProvider cache directory. No broad gallery/camera permission.
  Original images remain intact. Compression removes EXIF and respects all eight orientations.
- Up to 10 bounded JPEGs per record: short edge 1600 px, long edge 8192 px, 6M pixels, 1.5 MB each. Metadata queries exclude
  image blobs. SHA-256 prevents duplicate photos on one record; repeats/refunds do not copy an old receipt implicitly.
- Pending photos apply together with form Save; removal has undo. The viewer supports pinch, pan and double tap.
- Room stores bounded image blobs, so financial/photo edits, deletion/undo and restore remain atomic after interruption.
- Full manual ZIPs contain exact JPEG bytes, metadata, JSON, CSV, format/schema and per-file checksums. Analysis exports
  contain photo metadata without images. Version 1 copies remain readable; current Room and export format are version 2.
- Restore stages bounded streams under generated private names, validates every field/reference/photo/checksum, rejects
  partial exports, saves a safety copy, then replaces everything in one transaction. Cancellation discards staged files;
  database failure rolls back. Export → restore → export retains financial and photo data.

## Looks

- Two palettes, both following the phone's light/dark mode: **black & white** (the FatCodex look, the default) and
  **avocado**, adapted from published themes rather than invented: the light variant from the "Avocado" KDE Plasma colour
  scheme (a light cream of avocado flesh for the page, stone-brown text and times, skin-green actions), the dark one from the "Avocado" Omarchy theme
  (true black, light yellow-green text, bright green actions, warm yellow times). Sources and values: [licenses.md](licenses.md).
- Every colour is a token in `core-ui/Theme.kt`; `accent`/`onAccent` colour the send button, chosen chips, text actions and
  question bars. In black & white the accent equals the text colour, so that look is unchanged.
- The choice is a property of the phone (`theme` in the `app` preferences), like the lock: not part of the journal, not in
  exports, kept by "erase everything". `PaletteTest` keeps every text colour at WCAG 4.5:1 on its background in all four
  variants.

## Deliberate limits

No payment methods, account balances, new income bookkeeping, bank integration, exchange-rate service, charts, budgets, forecasts, chat,
financial advice or device sync. Real API behaviour is checked through the documented protocol and stand-in server tests;
no live user key is used by automated verification.
