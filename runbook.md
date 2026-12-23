# lego-data-ingress runbook

What this service does today, how its parts fit together, the rules that keep the BrickLink account safe, and
how to operate and diagnose it. Written as current state (HOMELAB-24). The earlier 3,000-line runbook and the
inventory-sync playbook, with their phase-by-phase history, are kept in
`00-workspace/docs/legacy/lego-data-ingress/`. They describe removed jobs and tables; don't follow them.

For a property's full list of keys and defaults, read the `@ConfigurationProperties` class named in
[Configuration](#configuration). The code is the reference; this document does not copy it.

Intake of a physical item up to a local BrickLink draft is done by lego-data-service: see its
`playbook.md` and `runbook.md`.

## The picture

```text
                       lego-data-service: intake, local DRAFT listing (unpriced or fixed price)
                                                   |
  every environment                                v
  BricklinkWantListSyncJob ---- what I sell ----> marketplace_pricing.want_list_item
                                                   |
  one deployment (SANDBOX)                         v
  BricklinkPricingCrawlJob --- catalogifs.ajax --> marketplace_pricing.market_snapshot + market_listing
                                                   |   (shared, append-only market history)
  every environment                                v
  RepriceJob: decide -> guard -> record pricing_decision -> (APPLY) ACCEPTED + sync request
                                                   |   immediate hand-off, or left PENDING for the job
                                                   v
  BricklinkMarketplaceSyncJob: claim -> safety check -> BrickLink write -> read-back -> local state
                                                   |
  read-only watchers                               v
  BricklinkInventoryReconciliationJob (drift)   BricklinkLotAuditJob (lower-env lots never public)

  Orders:     BricklinkOpenOrderProbeJob (read BrickLink orders) -> FulfillmentScheduledSyncJob (PROD writes)
  Photos/catalog: S3 upload events -> Kafka -> photo, BrickLink, Rebrickable and LEGO wooden toys catalog ingestion
  Images:     ImageHostingScheduledSyncJob -> Flickr albums + flic.kr short links (via lego-imaging)
```

In plain words: each environment says which items it is selling. One crawler fetches the BrickLink market for
all of them into a shared schema. Each environment then decides its own prices from that market, checks every
price against a guard, and hands accepted prices to the marketplace sync worker. That worker is the only code
that writes to BrickLink lots, and it re-verifies everything just before it writes.

## Safety invariants

These hold in every environment. Code enforces each one; the class is named so it can be checked.

| Invariant | Enforced by |
| --- | --- |
| **One BrickLink account for every environment.** Lower environments may only use their own stockroom: SANDBOX `C`, DEV `B`. Stockroom `A` and public lots are PROD only. | `LegoEnvironment` / `BricklinkStockroomPolicy` (lego-data); the sync worker's safety services; `BricklinkLotAuditJob` checks it independently |
| **Every lot carries an ownership block** in its remarks: `[SYSTEM_BEGIN] LEGOHUNTER_MANAGED=true; LEGOHUNTER_ENV=<env>; MARKETPLACE_LISTING_ID=<id>; ITEM_INVENTORY_UUID=<uuid> [SYSTEM_END]`. A write to a lot whose block is missing, malformed or names another environment, listing or item is blocked. Human remarks outside the block are kept. | `BricklinkRemoteInventorySafetyService`, `BricklinkListingCreateSafetyService` |
| **Remote first.** The local price changes only after BrickLink's read-back shows the new price. A draft's first price is the exception: it is set with the create request. | `BricklinkMarketplaceSyncService` |
| **A lot is created at most once.** The new lot id is saved before the read-back. A retry resumes from it, or finds the lot by its ownership block. | `BricklinkMarketplaceSyncService` (HOMELAB-15) |
| **Orders are PROD-only writes.** ShipStation orders, BrickLink order status and Drive Thru emails are written only when `lego.environment.production=true`, which is set only in `application-prod.yml`. Lower environments read orders. | `FulfillmentSyncService` |
| **The environment must match its database.** Startup fails if `lego.environment` (code and production flag) does not match the connected schema. | lego-data starter (HOMELAB-19/34) |
| **Never copy listing or marketplace state from PROD to a lower environment.** Item data may be copied. | Owner rule; seeding (HOMELAB-40) creates fresh stockroom lots |

## What runs where

From `application-<profile>.yml`. Kubernetes runs `<env>,kubernetes`, and the later profile wins, so the
`kubernetes` profile's crawl interval (3 min) applies in the cluster. A local run defaults to `sandbox,local`.

| Job | SANDBOX | DEV | PROD |
| --- | --- | --- | --- |
| `BricklinkWantListSyncJob` | on | on | off |
| `BricklinkPricingCrawlJob` (shared crawler) | **on, the only one** | off | off |
| `RepriceJob` | `APPLY` | `DRY_RUN` | off |
| `BricklinkMarketplaceSyncJob` | `APPLY`, stockroom C | `APPLY`, stockroom B | off |
| `BricklinkInventoryReconciliationJob` | on (hourly) | off | off |
| `BricklinkLotAuditJob` | on (30 min) | off | off |
| `BricklinkOpenOrderProbeJob` | every 5 min, writes local staging only | every 5 min, local staging only | hourly |
| `FulfillmentScheduledSyncJob` | maps only (apply off) | maps only (apply off) | hourly, applies |
| `ImageHostingScheduledSyncJob` | every 5 min, applies (`kubernetes` profile) | same | same |
| `LegoWoodenToysCaptureJob` | weekly (Sunday 04:15) | every two weeks (1st and 15th, 04:15) | off (monthly when switched on) |
| `RebrickableCatalogCaptureJob` | weekly (Sunday 05:15) | off | off |
| `BricklinkCatalogCaptureJob` | weekly (Sunday 05:45), through the SANDBOX web gateway | off | off (PROD has no web gateway yet) |

PROD go-live for pricing and sync is tracked in epic HOMELAB-84. When PROD runs them, the lot audit should move
to PROD, where a SANDBOX feature deploy cannot switch it off.

Every scheduled job holds a ShedLock lock and runs with a fixed delay, measured from the end of the previous
run. A job needs both its `enabled` and its `scheduled.enabled` switch.

## Pricing

### Want list: `BricklinkWantListSyncJob` (hourly)

Keeps this environment's rows in `marketplace_pricing.want_list_item`, one per canonical item + condition
(`N`/`U`) + completeness (`S`/`C`/`B`/`X`) it has a priceable listing for (`ACTIVE` or `DRAFT`, recognised
condition, a completeness, a catalog item with type and number). It writes and prunes only rows with its own
environment code. A row not confirmed for `prune-after` (2 days) is deleted.

### Shared crawler: `BricklinkPricingCrawlJob` (SANDBOX, every 3 min in the cluster)

Crawls the combined want list once, for every environment. Each run:

1. **Targets:** creates a `crawl_target` per wanted item + `N`/`U`, re-enables targets that are wanted again,
   and disables ones no environment wants.
2. **Blackout:** stops (outcome `BLACKOUT`) inside the blackout window, which is weekdays 21:30–08:30 New York
   time.
3. **Claim and fetch:** claims `worker-batch-size` (1) due targets, then fetches `catalogifs.ajax`. It first
   resolves BrickLink's `idItem` through `searchproduct.ajax` when it is not known.
4. **Store:** writes one `market_snapshot` per success and one `market_listing` per lot. An empty market is a
   success. Every attempt is logged as a `crawl_attempt` row.
5. **Release:** after a success, the target is due again after `crawl-cadence` (7 days). After an item failure,
   it is due again after `retry-backoff` (6 h), or after a full cadence once `max-attempts` (3) failures in a
   row are reached.

**Outages** (any redirect such as the maintenance page, 403/429, 5xx, I/O or timeout; `BricklinkOutageClassifier`)
do not count against the target. The run stops at the first outage, with outcome `OUTAGE`, and no manual reset is
needed afterwards (HOMELAB-78).

**Extended Descriptions** (HOMELAB-229, `lego.bricklink.pricing.crawl.extended-description`, on in SANDBOX).
BrickLink limits a lot's short description to 255 characters, and sellers put the detail (box, instructions,
missing parts) in the Extended Description. `catalogifs.ajax` only flags it (`hasExtendedDescription`). The text
is in the seller's store, where only a browser gets it, so the crawler asks this environment's BrickLink web
gateway (`GET /stores/{seller}/lots/{lot}/extended-description`): two BrickLink page requests per read. It goes
into `market_listing.extended_description`, with `extended_description_fetched_at` saying when it was read.

- A lot without the flag is never read.
- A lot read before, whose short description is unchanged and whose text is younger than `refresh-after` (30
  days), gets the text of its previous row with no request. The copy keeps the original read time.
- Every other flagged lot is read: a new lot, a lot whose short description changed, and a lot whose text is
  older than `refresh-after`. `refresh-after: 0` never reads a lot again for its age.
- A read that fails never fails the crawl. The listing is stored without the text, or with its previous text
  when its short description is unchanged, and the lot is tried again at its next crawl.
- A run stops reading after a gateway that cannot work (signed out, recovering, busy, unreachable), after
  `max-failures-per-run` (3) failed reads, or after `max-reads-per-run` (30) reads. Log line:
  `bricklink.pricing.crawl.extended_description.stopped reason=...`.
- Each run that met a flagged lot logs
  `bricklink.pricing.crawl.extended_descriptions read=.. reused=.. keptOld=.. notRead=.. lotsGone=.. failed=.. stoppedBy=..`.

To test crawler changes from a branch, point it at `lego.marketplace-pricing.schema=marketplace_pricing_scratch`,
never at the real schema.

### Reprice: `RepriceJob` (every 10 min in SANDBOX and DEV)

The one pricing job (HOMELAB-23/65/66). For each candidate listing, in one transaction:

1. **Decide** a price (`BricklinkPricingDecider`, next section).
2. **Guard** it (`RepriceGuard`).
3. **Record** a `pricing_decision`, with `guard_status_code` (`PASSED`/`BLOCKED`) and `guard_reason_code`.
4. **Accept** (only in mode `APPLY`): the decision becomes `ACCEPTED`, and a `PENDING` sync request is queued:
   `PRICE_UPDATE` for a listing with a lot, or `LISTING_CREATE` for a draft, which gets its local price in the
   same transaction.

After the commit, up to `immediate-sync-limit` (5) requests go straight to the sync worker, through the same claim
and checks as the job. The rest wait for the sync job. Nothing is handed off unless marketplace sync is also in
`APPLY`.

Candidates are `ACTIVE`/`DRAFT` BrickLink listings with a catalog item and (unless fixed price) a recognised
condition and completeness, whose newest matching market snapshot has no decision yet. Fixed-price listings are
recorded `SKIPPED` once. SANDBOX and DEV set `require-current-snapshot: true`, so a listing without a snapshot
waits instead of failing. A listing with a sync request still `PENDING` or `CLAIMED` gets no decision until that
change finishes.

| Mode (`lego.pricing.reprice.mode`) | Guard passed → | Writes |
| --- | --- | --- |
| `DRY_RUN` | `PROPOSED` | the decision only |
| `APPLY_LOCAL_ONLY` | `APPLIED` | the decision and `marketplace_listing.unit_price`; no BrickLink write |
| `APPLY` | `ACCEPTED` | the decision and the sync request, then the hand-off |

Decision statuses: `PROPOSED`, `BLOCKED` (the guard said no), `SKIPPED` (fixed price), `FAILED` (no price
could be decided), `ACCEPTED` (request queued), `APPLIED` (BrickLink confirmed), `SYNC_FAILED` (the request
ended `BLOCKED`, or `FAILED` with no attempts left; HOMELAB-64).

### How a price is decided

Algorithm `bricklink-market-position-v2` (from the HOMELAB-13 analysis:
`00-workspace/context/pricing-plane/pricing-algorithm-analysis.md`). Buyers buy the cheaper lots, so the
formula prices at a chosen **percentile** of the competing lots, not above the market.

**Comparables** are the lots in the newest snapshot with the same condition **and** sub-condition (Sealed,
Complete, Incomplete) as the listing. Excluded: the listing's own lot, lots from `own-seller-names`, and lots
without a positive price in the listing's currency.

| Comparables | Price | Reason |
| --- | --- | --- |
| 3 or more | Outliers above `outlier-max-ratio-to-median` (3×) are dropped first. Then the **target percentile** of the rest, interpolated. | `MARKET_POSITION` |
| 2 | lower + (higher − lower) × `two-comparables-fraction` (0.25) | `TWO_COMPARABLES_WEIGHTED` |
| 1 | just under it: `min(p − min(3% of p, 10), max(p − 1, 1))` | `SINGLE_COMPARABLE_DISCOUNTED` |
| 0 | none: `FAILED`; set a price by hand | `NO_CURRENT_COMPARABLES` / `NO_EXACT_COMPARABLES` |

Then, in order:
- for used items, the box and instructions grade factors (SL 1.10 … P 0.85; missing counts as 1.0);
- the optional weekly step-down for unsold active listings;
- the per-run change limit: ± `maximum-change-per-run` (25%), and `maximum-absolute-change-per-run` where set (50.00 in SANDBOX and DEV);
- the `minimum-price` / `maximum-price` clamps;
- rounding to cents.

`pricing_decision.source_summary_json` records every input: target percentile, packaging, comparables, outliers
dropped, market price, step-down and whether the change limit applied.

**Target percentiles by preset** (`lego.pricing.reprice.algorithm.aggression`). For used items, your own item's
packaging picks the column: box and instructions (`BI`), one of the two, or neither.

| `aggression` | Intent | Used `BI` | Used one | Used neither | Sealed / other new |
| --- | --- | --- | --- | --- | --- |
| `QUICK` | sell within ~6 months | 0.55 | 0.20 | 0.15 | 0.10 |
| `BALANCED` (default) | sell within 12 months at the best price per sale | 0.65 | 0.35 | 0.25 | 0.20 |
| `PATIENT` | hold out for price; 18–24 months is fine | 0.75 | 0.45 | 0.35 | 0.30 |

Overrides use bracketed market keys, where the most specific key wins:

```yaml
lego:
  pricing:
    reprice:
      algorithm:
        aggression: BALANCED
        target-percentiles:
          "[U-C-BI]": 0.70      # Used/Complete with box and instructions
          "[N-S]": 0.25         # Sealed
        step-down:
          enabled: true         # 1%/week after 8 weeks unsold, at most 20% off, never below the 10th percentile
```

### The guard

`RepriceGuard` (`lego.pricing.reprice.guard.*`) decides whether a decided price may be sent. A blocked decision
records why in `guard_reason_code`.

| Guard reason | Blocks when |
| --- | --- |
| `PRICE_UNCHANGED`, `BELOW_MINIMUM_DELTA`, `BELOW_MINIMUM_DELTA_PERCENT` | the move is smaller than `minimum-price-delta`, or than `minimum-delta.percent` (2% in SANDBOX and DEV) |
| `ABOVE_MAXIMUM_ABSOLUTE_DELTA`, `ABOVE_MAXIMUM_PERCENT_DELTA` | the move is larger than `maximum-absolute-delta` / `maximum-percent-delta` (50.00 / 50%) |
| `BELOW_MINIMUM_CONFIDENCE`, `BELOW_MINIMUM_COMPARABLE_COUNT` | confidence < `minimum-confidence` (0.75), or comparables < `minimum-comparable-count` (3) |
| `BLOCKED_REASON_CODE`, `INELIGIBLE_REASON` | the decision's reason is in `blocked-reason-codes`, or not in `eligible-reason-codes` |
| `FIXED_PRICE`, `MISSING_FINAL_PRICE`, `MISSING_CURRENT_PRICE`, `CURRENCY_MISMATCH` | there is nothing valid to send |
| `NO_REMOTE_LISTING`, `DRAFT_HAS_REMOTE_LISTING` | a non-draft has no lot, or an unpriced draft already has one |

A draft's first price is checked against confidence and comparable count only. Confidence by comparable count:
5+ is 0.90, 3–4 is 0.75, 2 is 0.60, 1 is 0.40. Keep the algorithm's change limits at or below the guard's
maximums, so a big correction happens over several runs instead of being blocked.

## Marketplace sync: `BricklinkMarketplaceSyncJob` (every 10 min in SANDBOX and DEV)

The only code that writes to BrickLink lots. It takes `PENDING` requests that are due, `batch-size` (5) per run:

| Type | What it does |
| --- | --- |
| `PRICE_UPDATE` | Reads the lot and checks safety, writes the price (and, outside PROD, the stockroom), reads it back. Only then does it move the local price and mark the decision `APPLIED`. |
| `LISTING_CREATE` | Re-checks the draft locally. Reads the whole store and compares each lot's ownership block with the item's UUID (never the item number). A lot for this listing, left by an earlier lost response, is taken over. A lot for the same item under **another listing** blocks the create with `REMOTE_LOT_EXISTS_FOR_ITEM` (HOMELAB-100). The same item under another environment's block is only logged. Otherwise it creates the lot and saves its id at once. Reads it back, checking ownership, stockroom and quantity 1, then marks the listing `ACTIVE`. A lot that fails the read-back is hidden in a stockroom (A in PROD, the environment's own elsewhere). |
| `DESCRIPTION_UPDATE` | Writes only the lot's Description (see "The lot Description" below). The read-back must show the text and unchanged remarks (HOMELAB-80). A text over 255 characters is `BLOCKED` with `DESCRIPTION_TOO_LONG` before anything is sent. |
| `LISTING_DELETE` | Seeded-item teardown (HOMELAB-40): deletes a lower-environment lot that is in this environment's stockroom and carries its ownership block. It is refused in PROD, and success is proven by the lot reading back as not found. The listing becomes `ENDED`. |

**The lot Description (HOMELAB-82)** is one rule, `BricklinkLotText` in lego-data, also used by lego-data-service:
1. the listing's description, otherwise its title;
2. `Visit ALBUM to see N photos.`, with the address as plain text and N the item's processed photos, when the
   item's Flickr album has an address (its short link first);
3. "See Extended Description for additional Item Condition notes.", when a processed photo has a caption **and**
   the Extended Description sync runs in `APPLY` here (otherwise buyers would be pointed at an empty field).

A text on its own is sent as typed; with the album sentence or the note after it, it ends with a period.

The address is plain text because BrickLink's store pages no longer show a link in a Description: an `<a>` tag is
stored but shown as its words only, and a plain address is shown in full but cannot be clicked (seen 2026-11-19
and 2026-11-25). Buyers copy the address. A lot that still holds the earlier `<a href>` form, or an old photo
count, shows as `DESCRIPTION_DRIFT` and is rewritten.

BrickLink stores `&` as `&amp;` and **silently cuts the stored text at 255 characters**, mid-address if need be
(measured 2026-11-19). So the length is counted as stored,
and a text that does not fit is never sent or trimmed: the owner shortens the listing's description or title.
lego-data-service refuses such an edit with the length in the message.

Request states: `PENDING → CLAIMED → SUCCEEDED | BLOCKED | FAILED`.
- **`BLOCKED`** is final. A safety check said no, and retrying would repeat an unsafe write. `last_error_message`
  starts with the check's code. BrickLink's own refusal of a change, `409 RESOURCE_UPDATE_NOT_ALLOWED`, is
  `BLOCKED` with `REMOTE_UPDATE_NOT_ALLOWED`: a retry would send the same change.
- **`FAILED`** means the request used up `max_attempts` (3). A claim spends an attempt; a failure that is not an
  outage puts the request back to `PENDING` after `retry-backoff` (6 h).
- A request left `CLAIMED` for longer than `stale-claim-timeout` (1 h), for example by a killed pod, is released
  at the start of the next run.

**BrickLink outages (HOMELAB-81).** A redirect, 401/403/429, 5xx or I/O failure is confirmed with one read-only
probe (`GET /colors/1`). If the probe fails, the request goes back to `PENDING` with its attempt given back, its
decision stays `ACCEPTED`, and the run stops (outcome `OUTAGE`). If BrickLink answers the probe, the failure
belongs to that request, and the attempt counts.

Safety-check codes you may see:
- **Local create checks:** `LISTING_NOT_DRAFT`, `REMOTE_INVENTORY_ALREADY_EXISTS`, `INVENTORY_NOT_SELLABLE`,
  `MISSING_BRICKLINK_COLOR_ID`, `REQUEST_PRICE_MISMATCH`, `NON_PROD_PUBLIC_VISIBILITY_FORBIDDEN`, `REMARKS_TOO_LONG`, …
  `CATALOG_ITEM_NOT_BRICKLINK`: the listing's catalog item belongs to another catalog, such as LEGO's wooden
  toys catalog. A lot is created only from a BrickLink catalog item; point the listing at the toy's BrickLink
  item, or leave it off BrickLink if BrickLink does not list it.
- **Remote checks:** `REMOTE_NOT_STOCKROOM`, `REMOTE_STOCKROOM_MISMATCH`, `REMOTE_SYSTEM_BLOCK_MISSING`,
  `REMOTE_SYSTEM_BLOCK_ENV_MISMATCH`, `REMOTE_SYSTEM_BLOCK_LISTING_MISMATCH`, `REMOTE_SYSTEM_BLOCK_INVENTORY_MISMATCH`.
- **Store search before a create:** `REMOTE_LOT_EXISTS_FOR_ITEM` (the item already has a lot under another
  listing; the message names the lot and that listing), `DUPLICATE_REMOTE_INVENTORY` (several lots for this listing).
- **Read-back:** `REMOTE_PRICE_MISMATCH`, `REMOTE_QUANTITY_MISMATCH`,
  `REMOTE_DESCRIPTION_MISMATCH`, `REMOTE_REMARKS_MISMATCH`.
- **The text itself:** `DESCRIPTION_TOO_LONG` (fix the listing's text), `REMOTE_UPDATE_NOT_ALLOWED` (BrickLink 409).

Mode `DRY_RUN` verifies and logs without claiming or writing. The `local` environment is always `DRY_RUN`.

## Store checks (read-only)

- **`BricklinkInventoryReconciliationJob`** reads the whole store once per run and reports drift against the
  local listings. It never writes to BrickLink. Drift types:
  - `MISSING_REMOTE_LOT` (usually sold);
  - `PRICE_DRIFT`, `QUANTITY_DRIFT`, `VISIBILITY_DRIFT`, `REMARKS_DRIFT`, `DESCRIPTION_DRIFT`;
  - `DESCRIPTION_TOO_LONG` (the text the listing calls for is over 255 characters as BrickLink stores it, for
    example after the album link arrived; fix the listing's text, nothing is queued);
  - `UNTRACKED_REMOTE_LOT` (the block names this environment, but no listing points at the lot).

  Price and Description changes still in flight (a `PENDING` or `CLAIMED` sync request on the listing) are not
  reported. An open web gateway request (`LOT_IMAGE_UPDATE`, `EXTENDED_DESCRIPTION_UPDATE`) does not count as in
  flight: it changes neither, and it may stay open for days while the gateway cannot work.
  Each drift logs `bricklink.inventory_reconciliation.drift`.
  With `inventory-reconciliation.queue-description-updates: true` (SANDBOX), each run also queues a
  `DESCRIPTION_UPDATE` for every `DESCRIPTION_DRIFT` (`bricklink.description_drift.queued`). That is how a new
  album link, or a caption added or removed, reaches the lot. A listing whose last `DESCRIPTION_UPDATE` ended
  without success within `retry-backoff` (6 h) is held back.
- **`BricklinkLotAuditJob`** checks independently that no lower-environment lot is public
  (`LOWER_ENV_LOT_PUBLIC`), in stockroom A, or in another environment's stockroom. It logs
  `bricklink.lot_audit.violation` at ERROR and never moves a lot: move it back by hand, then find out how it got
  there.
- **Description backfill:** `POST /internal/bricklink/marketplace-sync/description-backfill?apply=false` lists
  the `DESCRIPTION_UPDATE` requests it would queue for every `DESCRIPTION_DRIFT`; `apply=true` queues them.
  Always run the dry run first.

## Web gateway syncs (lot image, Extended Description)

Both write through this environment's `bricklink-web-gateway` (`lego.bricklink.web-gateway.base-url`, caller token
from `bricklink-web-gateway-caller.yml`), which holds the signed-in BrickLink website session. Both read the lot
through the official API and run the same ownership and stockroom checks first; the gateway checks the stockroom
again. A gateway that is signed out or unreachable, or a BrickLink API outage, puts the request back to `PENDING`
with its attempt given back (`deferral-delay`, 30 min) and stops the run. Each writes only when its own `mode` and
the marketplace sync's mode are both `APPLY`.

| Job | Request type | What it keeps in step | Recorded on `bricklink_marketplace_listing` |
| --- | --- | --- | --- |
| `BricklinkLotImageSyncJob` (HOMELAB-92) | `LOT_IMAGE_UPDATE` | the lot's custom image = the item's primary photo | `lot_image_md5`, `lot_image_synced_at` |
| `BricklinkExtendedDescriptionSyncJob` (HOMELAB-82) | `EXTENDED_DESCRIPTION_UPDATE` | the lot's Extended Description = the captions of the item's processed photos, one per line, in photo order, each once; cleared when none is left | `extended_description_hash` (SHA-256 of the text sent), `extended_description_synced_at` |

Each run compares the local database only (no BrickLink request), queues a request for every listing that is out
of date, and sends `batch-size` (3) of them. The text is built again when it is sent. Hand edits made on BrickLink
are not noticed.

**Length of the Extended Description.** LCMS sends at most **20,000 characters**, counted as BrickLink stores them
(`&` counts as 5). BrickLink names no limit; a 20,000-character text was shown in full on a SANDBOX lot
(measured 2026-11-25), and longer texts are untested. A longer text is never sent or trimmed: the request is
`BLOCKED` with `EXTENDED_DESCRIPTION_TOO_LONG` and the number of characters to remove, and the listing is queued
again after `retry-backoff` until the item's photo captions are shortened. Should BrickLink still cut a text
short (the gateway reads back only the start of the one sent), the request is `BLOCKED` with
`EXTENDED_DESCRIPTION_TRUNCATED` and both lengths. Log events:
`bricklink.extended_description.{queued,sent,deferred,blocked,too_long,truncated,dry_run_verified,dry_run_blocked}`.
Where they run: SANDBOX (both `APPLY`), DEV (both `DRY_RUN`), PROD (off until the gateway is there, HOMELAB-114).

## Orders and fulfillment

- **`BricklinkOpenOrderProbeJob`** reads open BrickLink orders. With `apply=true` it stages them in this
  environment's database (`marketplace_order`, `marketplace_order_item`, `marketplace_order_payload`, one
  `marketplace_order_sync_run` per run). It never writes to BrickLink.
  While BrickLink cannot be used (a redirect such as the maintenance page, 401 such as `TOKEN_IP_MISMATCHED`, 403,
  429, 5xx, I/O or timeout) a run logs one WARN `bricklink.order_sync.probe.outage_deferred`, records the run as
  `OUTAGE_DEFERRED` and counts `bricklink_order_sync{outcome="outage_deferred"}`; the next run that reaches BrickLink
  reads every open order. This is the same rule the queued syncs use (`BricklinkRestOutageClassifier`). A refused
  token therefore shows up only as WARN lines and deferred runs and requests: it needs its own alert.
  The lot audit and the inventory reconciliation log the same cases as WARN `bricklink.lot_audit.outage` and
  `bricklink.inventory_reconciliation.outage` (no stack trace); their report outcome stays `FAILED`.
- **`FulfillmentScheduledSyncJob`** maps invoiced, staged orders to ShipStation orders, records shipments and
  marks BrickLink orders shipped. It writes only when `lego.fulfillment.sync.scheduled.apply=true` **and**
  `lego.environment.production=true`. Elsewhere it logs `fulfillment.sync_job.apply_suppressed` and maps only.
  In PROD this job and the order sync are both off until the PROD cutover (`application-prod.yml`): the
  legacy system processes the real orders until then. Turn both on together at the cutover.

## Photos, catalog and image hosting

S3 upload events arrive on Kafka (one topic per upload type, per environment). A photo is filed by its `uuid`
keyword onto an existing inventory item. A photo that cannot be filed is moved to `photos/rejected/` with the
reason logged as `photo.process.rejected`: no `uuid` keyword, neither a `bl` nor an `lwt` keyword, a uuid
that matches no inventory item (HOMELAB-97; it used to create a bare item), an unknown catalog number or
wooden toy key, a `bl` number that several item types share on a photo without a `type` keyword, a `bl` or `lwt` keyword that names another entry than the one the item is linked to in that
catalog, an unreadable image, a file that is not a JPEG, a file over the upload limit, or a conflict under
the sealed / built-once rules below.

**A photo names the catalog entry of its item with one or both of two keywords (HOMELAB-168).**

| Keyword | Names | Example |
|---|---|---|
| `bl` | A BrickLink item, by its item number. | `bl:7750-1` |
| `lwt` ("Lego Wooden Toy") | An entry of the LEGO wooden toys catalog (service `LEGO`, item type `W`), by its entry key. The Product Number is not accepted: several toys share one. | `lwt:330-train-1943` |
| `type` (optional) | The BrickLink item type of the `bl` number: `S` set, `G` gear, `B` book. Read in any case. | `type:G` |

**The `type` keyword (HOMELAB-186).** A catalog item is identified by service, item type and number.
BrickLink numbers each item type on its own, so set `918-1` ("Space Transport") and gear item `918-1`
("Chevrolet - Tanker BP") are different items.

- A `bl` number that one item type uses needs no `type`. That is nearly every number.
- A `bl` number that several item types share is rejected without `type`. The reason names the types, for
  example `G (Chevrolet - Tanker BP); S (Space Transport)`. No type is preferred.
- With `type`, the item of that type is used. A type that does not use the number is rejected.
- `type` on a photo without `bl` is ignored.

A photo of a wooden toy that BrickLink also lists may carry both. The stored object's key starts with the
`lwt` value when the photo has one, and with the `bl` value otherwise: `<key>/<uuid>/<md5>.jpg`. The log
lines of a photo carry `bricklink` and `lwt` in their context.

**An item has exactly one primary catalog link (HOMELAB-167),** and the database refuses a second
(`uq_iieci_one_primary_per_item`). What a photo does to the links:

- **`lwt`:** the wooden entry is what the item is, so it is the primary link.
  - The item is already linked to it as primary, which is the normal case after intake: nothing changes.
  - The item has no link yet: the wooden entry becomes its primary link.
  - The item's primary link is a BrickLink item: the wooden entry takes the primary role and the BrickLink
    link becomes secondary. The log line `photo.catalog.primary.changed` records it.
  - The item is linked to a different wooden entry: the photo is rejected.
- **`bl`:** a photo never changes which link is primary on the strength of a `bl` keyword.
  - The item is already linked to the `bl` item: nothing changes.
  - The item has no link yet, and the photo has no `lwt`: the `bl` item becomes its primary link.
  - The item's primary link is a wooden toys catalog entry, or the photo names one with `lwt`: the `bl`
    item is added as a secondary link.
  - The item is linked to a different BrickLink item, as primary or secondary: the photo is rejected.

For a rejected photo, correct the keyword, or change the item's link first
(`PUT /api/v1/inventory/{itemInventoryId}/catalog-links/{externalCatalogItemId}/primary` in
`lego-data-service` moves the primary role between an item's existing links).

The album of a wooden toy is named from its wooden catalog entry (HOMELAB-169); see "Which catalog entry
names the album" under image hosting.

**A photo is stored exactly as uploaded (HOMELAB-99).** Ingestion no longer scales or re-encodes a photo: the
bytes exported from the photo editor are the bytes kept in `lego-photos-<env>` and published to the image
host. It used to re-encode every photo as a 75%-quality JPEG of at most 2 MB.

- The photo's fingerprint (`item_inventory_photo.md5`) is taken from the picture alone
  (`PhotoFingerprintService`, HOMELAB-117): the file without its Exif and XMP (APP1), its Photoshop and IPTC
  block (APP13) and its comments. The colour profile and all picture data count. So two exports of one
  picture that differ only in keywords or caption have the same fingerprint, and a keyword-only re-upload
  updates the text without replacing the photo. The stored file is then not rewritten: it keeps the keywords
  it was first uploaded with, and the database holds the current ones.
- A photo stored before these changes has an older kind of fingerprint, so re-uploading the same export
  counts as new pixels once: the stored file is replaced, and the published photo with it (see "A
  re-uploaded photo" below).
- The size is decided by the export, so the export must carry the agreed size cap. An upload larger than
  `lego.photos.max-upload-bytes` (default 10,000,000; zero or less turns the limit off) is rejected.
- Only JPEG is accepted; nothing converts another format any more.
- The only scaled copy is made when the lot image is sent to BrickLink: the lot image sync scales the
  primary photo down in memory when it is over `lot-image.max-image-bytes` (2,000,000). That copy is not
  stored.

**What a photo may change on its item (HOMELAB-96).** A photo changes only what its keywords say: the three
condition grades (`item:`, `bc:`, `ic:`), and sealed, built once and New/Used under the rules below. Everything
else on the item stays as entered, including its description: a caption is stored on the photo
(`item_inventory_photo.caption`) and no longer overwrites `item_inventory.description`.

**The file's caption is the photo's caption, also when it has none (HOMELAB-82).** Lightroom writes nothing for
an empty caption, so a replacement upload (same item, same file name) without a caption clears the stored caption.
That is how the owner removes one. The cleared caption then leaves the Flickr photo and album descriptions and the
lot's Extended Description, and the lot Description loses its "See Extended Description" sentence when no caption
is left. An export preset that drops metadata clears captions the same way, so export with All Metadata.

**The cover is different: it stays until another photo claims it (HOMELAB-131, owner decision 2026-11-21).**
A replacement without the `primary` keyword keeps the photo's `is_primary` (`effectivePrimaryPhoto`). The cover
moves only when another photo is uploaded with `primary` (`setPrimaryPhoto`), or when a photo is uploaded with
`primary:false`. So re-exporting the cover without its keyword never leaves an album without a cover.

**Sealed and built-once rules** (`PhotoKeywordRules`), across all photos of one item. The photos win over what was
entered at intake. `sealed` alone means `sealed:true`.

| Photos of the item say | Result |
| --- | --- |
| sealed on any photo, `bo:true` on none | Item sealed, built once false, New. The lot is created with BrickLink's Sealed indicator. |
| no photo sealed, `bo:true` | Used |
| no photo sealed, `bo:false` | New |
| `sealed:false` | Not sealed; it may sit beside `bo:true` |
| sealed on any photo and `bo:true` on any photo (the same one included) | Conflict |
| two photos disagree (`bo:true` / `bo:false`, or `sealed:true` / `sealed:false`) | Conflict |
| no sealed and no bo keyword on any photo | Nothing changes |

A conflict rejects the photo being processed, which is the one that arrived second; the log line names the other
photo. A re-uploaded photo is judged against the item's other photos, not its own earlier values, and its stored
values are replaced. Each photo's own values are kept in `item_inventory_photo.sealed_keyword` and
`built_once_keyword` (NULL = no such keyword), with its raw keyword list in `keywords`. The check runs again
under the item's row lock when the photo is written, because several consumers can process one item's photos at
once. A lot that is already live is not updated when New/Used changes.

Listeners process photos
(`PhotoUploadS3EventListener`, `PhotoDeletedS3EventListener`), split BrickLink catalog and category XML, and
split Rebrickable catalog and theme CSVs into per-row topics. Per-row consumers upsert `external_catalog_item`
and `external_category`. Topics and groups are in `kafka.topic-configuration.*` (`KafkaCustomProperties`).

`ImageHostingScheduledSyncJob` keeps each item's photos in its Flickr album, through
lego-imaging. Manual endpoints are under `/internal/image-hosting/item-inventories/{id}/`: `sync-plan`,
`sync-plan/apply`, `repair-plan`, `repair-plan/apply` and `generated-description`. Prefer a plan, then apply it.

**Short album links are Flickr's own (HOMELAB-128).** An album's `short_url` is `https://flic.kr/s/` plus the
album id in base58, calculated in every environment with no API call. It replaced the production-only bit.ly
links. Each new album's link is opened once, signed out; a WARN `image_hosting.short_url.check.wrong_page`
means Flickr may have changed the form, so check the link by hand.

To move existing albums (bit.ly or empty) to their flic.kr link, run the backfill as a dry run first:
`POST /internal/image-hosting/short-url-backfill`. Read `rows[].bricklinkListings`: a lot with `tooLong: true`
would pass BrickLink's 255 characters with the new link, so shorten that listing's description first. Then run
it with `?apply=true`. Each changed album is marked `PENDING`, so the next scheduled image-hosting sync rewrites
its Flickr description with the new link (`UPDATE_ALBUM_METADATA`) and marks it `SYNCED` again; the BrickLink lot
Descriptions follow through reconciliation's `DESCRIPTION_DRIFT`. This is also the step that moves the legacy PROD
listings from bit.ly to flic.kr at the PROD cutover.

**The database is the system of record; Flickr is a published copy** (owner decision 2026-11-17).
- What Flickr should hold (photos, cover, album title and description) is computed from the database and the
  final-photo bucket.
- Repairs go from the database to Flickr. A change made directly on Flickr is drift: a sync plan reverses it.
- Only linkage is read back from Flickr. When an existing album belongs to the item, `repair-plan` records the
  album and photo ids, which of the item's photos the album already holds, and the album's current title. That
  records what Flickr has; it does not decide what Flickr should have. The next sync plan still brings the
  album to the database's state.
- Each environment has its own Flickr account (PROD: the Pro account; SANDBOX and DEV: one free account each).
  A free account holds 1,000 items and Flickr deletes the oldest above that. Do not repair those deletions:
  re-uploading puts the account over the limit again. Free space instead.

**Which catalog entry names the album (HOMELAB-169).** The item's primary catalog link, of any catalog
(`AlbumCatalogEntryReader`):

| Primary link | Album title | Album description |
|---|---|---|
| A wooden toys entry (service `LEGO`, item type `W`) | `Lego Wooden Toy - <Product Number>`, for example `Lego Wooden Toy - A/76` | The generated description, with the entry's English Title after the title in the first line, and without the Instructions condition and Built once facts. Then the item reference line. |
| Any other catalog item, such as a BrickLink set | `<item number> - <item name>` | The generated description (title, facts, captions, photo link), then the item reference line. |
| None | The item's description, or `Inventory <uuid>` | The generated description, then the item reference line. |

A wooden toy has no instructions and is not built, so those two facts are left out whatever the item holds for
them; Box condition and Sealed stay. Its first line reads, for example,
`Lego Wooden Toy - A/76. Goods Train, Locomotive and 2 Wagons in a box.`

The Product Number is the number LEGO printed, not the entry key, and LEGO reused numbers: the Ferry and a 1943
train are both 330. A wooden toy that also has a BrickLink link keeps the wooden title while the wooden entry is
the primary link. Moving the primary role to another link renames the album on the next sync.

**Which album belongs to which item.** A title names the catalog entry, so every copy of one set has the same
title, and so do two wooden toys that share a Product Number. The item's UUID tells them apart
(`ImageHostingAlbumIdentity`):
- Every album description the system writes ends with `Item reference: <uuid>`.
- An item with no album id is linked to an existing album only when that album's description carries the item's
  UUID. Legacy albums, whose whole description is the UUID, are recognised.
- No album carries the UUID: a new album is created, even when another album has the same title.
- Several albums carry the UUID: the plan is blocked as ambiguous. Remove or re-describe the duplicate on Flickr.

**Creating an album takes three calls.** Flickr creates an album from its cover photo alone, so the system then
puts every photo into it, and writes the description again once the short link exists (the first description
cannot hold the link). If either follow-up fails, the album keeps its id and is marked `FAILED`; the next job run
compares it with Flickr and repairs it. To check one album by hand:
`GET /internal/image-hosting/remote/albums/{albumId}/snapshot` shows what Flickr holds, and
`GET /internal/image-hosting/item-inventories/{id}/sync-plan` shows what would be repaired.

The job picks its work from database state. An album the database believes is in sync but Flickr holds
differently is not revisited by the job; the nightly difference report (below) finds it.

**Removing photos.** A photo that leaves the database leaves Flickr too (`HostedContentRemovalService`).

- **Delete one photo (every environment):** remove its object from the final-photo bucket
  (`lego-photos-<env>/<item>/<uuid>/<md5>.jpg`). The system deletes the photo on Flickr, the rows that link it,
  and the photo row, then brings the album back in step (its description lists captions). When that was the
  item's last photo, Flickr drops the empty album itself and the album row is removed. If Flickr refuses the
  deletion, nothing is removed and the event is retried; the log line is `image_hosting.removal.*` or
  `photo.delete.*`. Deleting the cover photo leaves the item without one: tag another photo `primary`.
- **Remove all of an item's photos (lower environments only):**
  `GET /internal/image-hosting/item-inventories/{id}/hosted-content` lists what would go;
  `POST .../hosted-content/purge` removes the photos from Flickr, the photo bucket and the database, and the
  album rows. Run it before a seeded-item teardown, which refuses an item that still has photos or an album.
  It can be repeated if it stops part-way.
- **Photos no item owns (lower environments only):** `GET /internal/image-hosting/orphans` lists every photo and
  album on the account that the database does not know; `POST /internal/image-hosting/orphans/delete`
  (`maxDeletes`, default 200) deletes those photos. Run it after a database reset. An album listed with
  `knownPhotos` above zero holds photos an item does own: look at it before deleting.

The two lower-environment operations answer 403 in production. The production account holds albums made by the
legacy system that this database does not know yet; a sweep there would call them all orphans.

**A re-uploaded photo.** When a photo is uploaded again with the same file name and new pixels, the sync job
replaces it on Flickr (plan action `REPLACE_PHOTO`). The job finds it by comparing the stored file's hash
(`item_inventory_photo.md5`) with the hash recorded at upload (`external_image.md5_at_upload`); the job's
`candidates_selected` log line counts these as `contentChanged`.

- PROD (Pro account): Flickr swaps the file in place. Same photo id, same album, nothing else changes.
- SANDBOX and DEV (free accounts, where Flickr refuses replace): the new file goes up as a new photo, takes
  the old photo's place in the album, and the old photo is deleted. The photo's Flickr id and URL change.
- A failed replacement is tried again on the next run. Log lines: `image_hosting.photo_replace.completed`,
  `.skipped`, `.failed`, `.old_photo_not_removed`; metric `image_hosting_photo_replace` by `outcome`.
- Setting: `lego.image-hosting.sync.photo-replacement.mode` (`AUTO`, `IN_PLACE`, `UPLOAD_AND_SWAP`).

**Staying under the account's item limit.** A free Flickr account (SANDBOX, DEV) holds 1,000 items and Flickr
deletes the oldest above that. Putting deleted photos back only makes Flickr delete others, so the system stops
before the limit (`ImageHostingHeadroomGuard`).

- Before a plan uploads new photos, the account's count and limit are read (and kept for
  `cache-seconds`). When the count plus the plan's new photos would pass `limit - reserve-items` (default
  1,000 - 100 = 900), the whole plan is held back: its actions come back `SKIPPED` with the reason, nothing is
  uploaded and nothing is marked failed. The item stays a candidate and is published once there is room.
- Updates to photos already on Flickr, album changes and deletions are never held back.
- An account with no limit (PROD's Pro account) is never held back. If the account cannot be read, publishing
  goes ahead and `image_hosting.headroom.unreadable` is logged.
- See where the account stands: `GET /internal/image-hosting/account-usage`. Log lines:
  `image_hosting.headroom.account_usage` (each reading) and `image_hosting.headroom.blocked` (a plan held back);
  metric `image_hosting_headroom_blocked`.
- To free space: delete photos no item owns (`/orphans/delete`), or remove the photos of items no longer needed
  (`/hosted-content/purge`).
- Settings: `lego.image-hosting.sync.headroom.enabled`, `reserve-items`, `cache-seconds`.
- Not covered: the legacy direct sync endpoint (`POST .../sync`), which is not used by the scheduled job.

**Nightly difference report.** Once a night (03:30 Eastern) every album the database knows is compared with
Flickr (`ImageHostingDifferenceReportService`). It reports and repairs nothing: no change on Flickr, none in the
database.

- **Read it:** `GET /internal/image-hosting/differences` returns the last report (204 when none has run since the
  service started; reports are kept in memory, so a restart clears it). `POST /internal/image-hosting/differences/run`
  compares now and returns the report. Log lines: `image_hosting.difference_report.completed` (the counts),
  `.album_differs` (one per album, at WARN), `.album_pending`, `.failed`. Metrics: `image_hosting_difference_report`
  (runs, by `outcome`), `image_hosting_difference_report_albums_checked` and `..._albums_different` (last
  complete run).
- **How it compares:** the album listing is read once for the whole account and gives each album's title,
  description, cover and photo count. An album's photo list is read only when the listing shows something off, or
  when it is the album's turn: every album is read in full once in `full-check-days` nights (default 7), because
  Flickr's photo count is a hint, not proof. `albumsReadInFull` says how many were read that night. What counts
  as a difference is decided by the same planner as an item's sync plan.
- **A finding and what to do.** Each finding carries `whatToDo`.

  | Finding | Meaning | What to do |
  | --- | --- | --- |
  | `TITLE`, `DESCRIPTION`, `COVER`, `PHOTO_ORDER`, `PHOTOS_NOT_IN_ALBUM` | Changed on Flickr; the photos are still there. | `POST /internal/image-hosting/item-inventories/{id}/sync-plan/apply` |
  | `EXTRA_PHOTOS` | The album holds photos the database does not list for the item. | Look at them, then apply the sync plan with `allowReviewRequired=true`. |
  | `PHOTOS_DELETED` | Flickr no longer has the photo, in the album or anywhere on the account. | The sync plan cannot bring it back. Lower environments: purge the item's hosted content and upload the photos again. Production: no procedure yet. |
  | `ALBUM_MISSING` | The album is gone. The detail says how many of its photos are left on the account. | As for `PHOTOS_DELETED`. |
  | `PHOTOS_NOT_PUBLISHED`, `PHOTO_REPLACEMENT_PENDING`, `PHOTO_METADATA_PENDING` | Work the database already shows as outstanding. | Nothing; the sync job does it. If it stays night after night, look at the job (headroom, failures). |
  | `CHECK_FAILED` | The album could not be compared. | Read the detail; the next run tries again. |

- **`accountLimitLikely`** on `PHOTOS_DELETED` or `ALBUM_MISSING` means the account is limited and at or past
  the count where publishing stops, so Flickr deleting its oldest items is the likely cause. Putting those photos
  back would only make Flickr delete others: free space first (see above).
- **`complete: false`** means the album listing could not be read; nothing is reported as missing on a partial
  view. `message` says why.
- `albumsOnHostUnknown` counts albums on the account the database does not know. In production those are the
  legacy system's albums; in a lower environment see the orphan list.
- Settings: `lego.image-hosting.sync.difference-report.enabled` (on under the `kubernetes` profile), `cron`,
  `zone`, `full-check-days`.

## LEGO wooden toys catalog capture

LEGO publishes its catalog of wooden toys at `https://www.lego.com/en-us/history/wooden-toys/overview`. The capture
copies it into this environment's uploads bucket: every entry's fields, and every picture except LEGO's stock
"image on its way" picture. It reads lego.com and the database and writes only to the bucket. Loading the capture
into the database is a separate step, started by the capture file arriving in the bucket: see
[LEGO wooden toys catalog load](#lego-wooden-toys-catalog-load).

**What a run does** (`LegoWoodenToysCaptureService`):

1. **Reads the catalog.** About 23 overview pages, requested as page data, with a pause between requests. A
   server error is tried again.
2. **Checks it.** The run stops, writing nothing, when a page cannot be read, when the entries read are not
   exactly the number the site reports, or when it read under 90 percent of the captured entries the database
   holds. A changed page layout must not look like an emptied catalog.
3. **Compares with the database.** An entry is changed when it is new, when LEGO's version or update time
   differs, or when its pictures differ. When nothing is changed the run ends as `UNCHANGED` and writes nothing.
4. **Puts the new pictures in the bucket**, one at a time, at
   `lego/wooden-toys/images/<entry id>/<picture id>-<file name>`. Only pictures the database does not hold are
   downloaded. A picture an earlier run already put in the bucket is not downloaded again.
5. **Puts the capture file last**, at `lego/wooden-toys/catalog/<capture time>.json`
   (`WoodenToysCaptureFile`). It lists every entry, and for each picture its object key, size and SHA-256. A
   picture the database already held is listed without them (`alreadyHeld`). An entry with a picture that could
   not be captured says so (`picturesIncomplete`), so the load does not take that picture for one LEGO removed.

**The stock picture.** LEGO attaches the same placeholder picture to every entry that has none (226 of 667
entries on 2026-11-26). It is refused by its id before download and by its checksum after; both are in
configuration (`stock-picture-asset-ids`, `stock-picture-sha256`). A picture attached to more than
`shared-picture-limit` (20) entries is taken for a new stock picture: it is not downloaded and is reported in
`suspectSharedPictures`. If that happens, look at the picture; if it is a new placeholder, add its id and
checksum to the configuration.

**Outcomes.**

| Outcome | Meaning |
| --- | --- |
| `COMPLETED` | Pictures and a capture file were written |
| `UNCHANGED` | Nothing differs from the database; nothing written |
| `DRY_RUN` | The counts say what a run would do; nothing downloaded or written |
| `STOPPED` | A check on the site's answer did not pass; no capture file. `message` says which |
| `FAILED` | A request or a write failed after its retries; no capture file. Pictures already in the bucket stay and are reused |

A picture the site answers "not found" for, or one over `max-picture-bytes` (60 MB), is listed in
`pictureProblems` and left out; its entry is still captured. Such a picture is tried
again on every run. A captured picture whose size is not the size LEGO states for it is kept and listed in
`pictureSizeDifferences`.

**Switches** (`lego.catalog-capture.lego-wooden-toys`). `enabled` creates the capture and its endpoint;
`scheduled.enabled` adds the scheduled run (`scheduled.cron`; the default is monthly, 04:15 on the 2nd). SANDBOX
runs it every Sunday at 04:15, DEV on the 1st and the 15th at 04:15 (cron has no 14-day interval), and PROD has
both switches off; when PROD is switched on it takes the monthly default. The scheduled run starts the capture
in the background, so it does not hold up the other scheduled jobs. A run right after a load finds nothing
changed and writes nothing.

**Run it by hand.**

```bash
# What would a run do? Reads lego.com and the database; writes nothing. Takes about a minute.
curl -X POST "$INGRESS/internal/catalog-capture/lego-wooden-toys"
# A real run. The first one downloads about 500 pictures, 1.4 GB.
curl -X POST "$INGRESS/internal/catalog-capture/lego-wooden-toys?apply=true"
# Is it still running, and how did the last run go? (kept in memory; lost when the pod restarts)
curl "$INGRESS/internal/catalog-capture/lego-wooden-toys"
```

`force=true` writes a capture file even when nothing is changed. The result is also logged as
`lego_wooden_toys.capture.result`.

**Metrics** (label `source="lego_wooden_toys"`): `catalog_capture_job_total{outcome}`,
`catalog_capture_last_run_failed` (1 after a `STOPPED` or `FAILED` run), `catalog_capture_last_success_timestamp_seconds`,
`catalog_capture_entries_current`, and `catalog_capture_attention_current{kind}` for `picture_problems` and
`suspect_shared_pictures`. A dry run is counted and changes no gauge. Alerts `CatalogCaptureFailed` and
`CatalogCaptureNeedsAttention` are in `lego-server-configuration/prometheus/prometheus-alerting-values.yaml`.

The pictures are LEGO's property. They stay inside the system; nothing publishes them.

## LEGO wooden toys catalog load

A capture file arriving in the uploads bucket starts the load of the catalog into this environment's database.
Nothing else starts it: there is no schedule and no endpoint. The load reads the bucket and writes to the
database. It never writes to the bucket, and it deletes one thing from it: the object of a picture that is in
the database.

**The path.**

```text
capture file put at lego/wooden-toys/catalog/<capture time>.json
  -> bucket event -> <env>-s3-events -> S3EventRouter -> <env>-upload-lego-wooden-toys-catalog
  -> LegoWoodenToysCatalogS3EventListener: reads the file, sends one message per entry and one that ends it
  -> <env>-lego-wooden-toys-catalog-entry -> LegoWoodenToysCatalogEntryConsumer
  -> LegoWoodenToysCatalogLoadService: loads each entry, then reports
```

- Picture objects under `lego/wooden-toys/images/` are not routed. Each is read when its entry is loaded.
- A message carries the entry's fields and the object keys of its pictures, never picture bytes.
- Every message of one capture has the capture file's key as its Kafka key, so they stay in one partition and
  in order. The consumer takes one message at a time (`max-poll-records: 1`).

**What is written** (`LegoWoodenToysCatalogEntryLoader`).

| Table | Row |
| --- | --- |
| `external_catalog_item` | Service `LEGO` (1), item type `W`. `external_item_key` is the entry's address slug, `external_unique_key` LEGO's id of the entry. `item_name` is the English title, or the Danish one when there is none. `year_released` is the first 4-digit year in the Launch Year text. |
| `lego_wooden_toy_catalog_item` | Every field as LEGO wrote it, `entry_source` `LEGO_COM`, LEGO's version and update time, and `captured_at`: when the capture that last wrote the entry was taken. |
| `lego_wooden_toy_catalog_item_image` | One row per picture with its bytes, `image_source` `LEGO_COM`. |

**Rules.**

- A stored entry is found by LEGO's id first, then by its slug. A slug LEGO changed updates the row.
- A stored entry that is already as the capture says is not written to. Loading the same capture file again
  changes nothing.
- An entry is never deleted. A stored entry from lego.com that the capture does not list is reported as missing
  and kept, because an owned item may point at it.
- A custom entry (`entry_source` `CUSTOM`) and a custom picture (`image_source` `CUSTOM`) are never changed,
  moved, removed or reported as missing. A capture entry whose key a custom entry holds is rejected.
- A picture is stored only when its object has the size and SHA-256 the capture file states. LEGO's stock
  picture is refused by its checksum. Pictures are stored one at a time, each in its own statement; the largest
  is about 41 MB, so one is held in memory at a time.
- **A picture's statement is twice its size.** The MySQL driver sends the bytes as hex text. The statement must
  fit the server's `max_allowed_packet`, so a server at 64 MB stores pictures up to about 32 MB and rejects a
  larger one with "too large for the database". `max-picture-bytes` (60 MB) needs `max_allowed_packet` at
  128 MB or more. After the server setting is raised, restart the pod (its connections keep the old limit) and
  run a capture: it offers the rejected pictures again.
- A stored picture from lego.com that its entry no longer lists is removed, unless the entry says
  `picturesIncomplete`. A picture LEGO replaced (same picture id, other bytes) is replaced. Reordered pictures
  are moved without reading their bytes.
- **A picture's object is deleted from the bucket once the picture is in the database** (owner's decision,
  2026-11-29): right after it is stored, and also when a load finds the object of a picture the entry already
  holds. The object of a rejected picture stays, so the next capture does not download it again. Only keys
  under `lego/wooden-toys/images/` are ever deleted. A delete the bucket refuses is logged
  (`lego_wooden_toys.load.picture_object_not_deleted`) and tried again by the next load.
  `delete-loaded-picture-objects: false` (`lego.catalog-capture.lego-wooden-toys`) keeps the objects.
- An entry from an earlier capture does not overwrite one stored by a later capture: it is rejected.
- A problem with an entry rejects that entry, and a problem with a picture rejects that picture. Neither stops
  the rest, and each is in the report with its reason.

**The report.** A load ends with one log line, `lego_wooden_toys.load.result`, and the same report is kept for
the status endpoint (in memory; lost when the pod restarts):

```bash
curl "$INGRESS/internal/catalog-load/lego-wooden-toys"
```

| Field | Meaning |
| --- | --- |
| `entriesInFile`, `entriesSeen` | Entries the file lists, and how many this instance handled |
| `entriesAdded`, `entriesChanged`, `entriesUnchanged` | Every loaded entry is in one of these |
| `entriesRejected`, `rejectedEntries` | Entries not loaded, each with its reason |
| `entriesMissing`, `missingEntries` | Stored entries from lego.com the capture no longer lists (kept) |
| `picturesAdded`, `picturesRemoved`, `picturesMoved`, `bytesAdded` | What happened to pictures |
| `pictureObjectsDeleted` | Picture objects deleted from the bucket because their picture is in the database |
| `picturesRejected`, `rejectedPictures` | Pictures not stored, each with its reason |

| Outcome | Meaning | What to do |
| --- | --- | --- |
| `COMPLETED` | Everything in the file is loaded or was already loaded | Nothing |
| `COMPLETED_WITH_PROBLEMS` | Loaded, with rejected entries or pictures, or missing entries | Read the lists. A rejected picture is offered again by the next capture, because the database still does not hold it |
| `INCOMPLETE` | The pod restarted during the load, so this instance handled only part of the file. The entries it handled are loaded; the counts are partial | Write the capture file again (`force=true` on the capture endpoint) for a full report. Loading again is safe |
| `FILE_REJECTED` | The file could not be read, is not a capture this load reads (schema version, source, no entries), or its entries could not be queued. Nothing was loaded. `message` says why | Fix the cause and write the capture file again |

Each rejected entry and picture is also logged when it happens, as `lego_wooden_toys.load.entry_rejected` and
`lego_wooden_toys.load.picture_rejected`.

**Metrics** (label `source="lego_wooden_toys"`): `catalog_load_job_total{outcome}`,
`catalog_load_last_run_failed` (1 after an `INCOMPLETE` or `FILE_REJECTED` load),
`catalog_load_last_success_timestamp_seconds`, `catalog_load_entries_current{result}` for `added`, `changed`,
`unchanged`, `missing` and `rejected`, and `catalog_load_pictures_current{result}` for `added`, `removed` and
`rejected`. A failed load changes only the failed gauge.

**First load in an environment.** Start a capture by hand with `apply=true` (above). It downloads about 500
pictures, 1.4 GB, into the bucket and writes the capture file; the load then stores about 667 entries and those
pictures in the database. Check with:

```sql
SELECT COUNT(*) FROM lego_wooden_toy_catalog_item WHERE entry_source = 'LEGO_COM';
SELECT COUNT(*), SUM(byte_size) FROM lego_wooden_toy_catalog_item_image WHERE image_source = 'LEGO_COM';
```

After a load, a dry run of the capture must report `entriesChanged` 0.

**What stays in the bucket.** The dated capture files, which are the record of what LEGO published at each
capture (the bucket has no expiry), and the object of any picture that is not in the database yet. After a
load with no rejected picture, `lego/wooden-toys/images/` is empty.

## Rebrickable catalog capture

Rebrickable publishes its themes and sets as two gzip CSV files and rebuilds them daily. The capture fetches
both and puts them in this environment's uploads bucket, where the upload pipeline loads them as it loads a
file uploaded by hand (HOMELAB-174). It reads Rebrickable and the database and writes only to the bucket.

**What a run does** (`CatalogFileCaptureService`, with `RebrickableCatalogFileSource`):

1. **Fetches both files**, themes first, with a pause between the two requests. A server error is tried again.
2. **Checks them, before anything is put.** Each file is read to its end as the load will read it. The run
   stops, writing nothing, when a file is not a gzip CSV file with the columns the load reads, when it has a
   row without its key, when it carries no rows, or when it carries under 90 percent of the rows the database
   holds (`minimum-row-ratio`). A changed download must not look like an emptied catalog.
3. **Puts the themes file** at `rebrickable/category/<capture time>-themes.csv.gz`.
4. **Waits until every theme of that file is in the database**, looking every 5 seconds for up to 10 minutes
   (`category-load-poll`, `category-load-timeout`). A set is linked to its theme only when the theme is already
   there, and the link is not repaired later.
5. **Puts the sets file** at `rebrickable/catalog/<capture time>-sets.csv.gz`.
6. **Removes its own older files**, keeping the newest two per kind (`keep-files`). Only a key of the form
   `<capture time>-themes.csv.gz` or `<capture time>-sets.csv.gz` is the capture's own; a file uploaded by hand
   is never removed.

There is no "unchanged": every run that passes the checks is loaded.

**Outcomes.**

| Outcome | Meaning |
| --- | --- |
| `COMPLETED` | Both files were put in the bucket |
| `DRY_RUN` | Both files were fetched and checked; nothing written |
| `STOPPED` | A file did not pass a check; nothing written. `message` says which |
| `FAILED` | A request or a write failed after its retries, or the themes were not in the database in time. When the themes were late, the themes file is in the bucket and the sets file is not |

**Switches** (`lego.catalog-capture.rebrickable`). `enabled` creates the capture and its endpoint;
`scheduled.enabled` adds the scheduled run (`scheduled.cron`; the default is 05:15 every Sunday). SANDBOX has
both on. The scheduled run starts the capture in the background, so it does not hold up the other scheduled
jobs.

**Run it by hand.**

```bash
# What would a run do? Fetches and checks both files; writes nothing.
curl -X POST "$INGRESS/internal/catalog-capture/rebrickable"
# A real run.
curl -X POST "$INGRESS/internal/catalog-capture/rebrickable?apply=true"
# Is it still running, and how did the last run go? (kept in memory; lost when the pod restarts)
curl "$INGRESS/internal/catalog-capture/rebrickable"
```

The result lists each file with its size, its rows, the rows the database held, and the key it was put at. It
is also logged as `catalog_capture.result source=rebrickable_catalog`. Each of the two loads then ends with its
own report: see "Catalog file loads" below.

**Metrics** (label `source="rebrickable_catalog"`): the same as the wooden toys capture, without the attention
gauge. `catalog_capture_entries_current` is the rows of both files together. The alert `CatalogCaptureFailed`
covers this source.

**First load into an empty database.** Run the capture twice. A theme is linked to its parent theme only when
the parent is already stored, and the rows of one file are not written in file order, so the first load can
leave a theme without its parent. The second load repairs it.

## BrickLink catalog capture

BrickLink gives its catalog as XML files on its Catalog Download page, to a signed-in member only. The capture
asks this environment's BrickLink web gateway for them, because the gateway holds the signed-in session, and
puts them in the uploads bucket, where the upload pipeline loads them as it loads a file uploaded by hand
(HOMELAB-174). It reads BrickLink and the database and writes only to the bucket. What the load then does, and
what "no longer listed" means, is in "BrickLink catalog reload" below.

**What a run does** (`CatalogFileCaptureService`, with `BricklinkCatalogFileSource`):

1. **Asks the gateway for four files**, one request each with a 10 second pause between them (`request-pause`):
   the categories, then the catalog items of each configured item type (`item-types`: sets, gear, books). The
   gateway runs each request on its one browser thread, so a download never runs beside a lot change.
2. **Checks them, before anything is put.** Each file is read to its end. The run stops, writing nothing, when
   a file is not a well-formed XML `CATALOG`, when an entry has no category id or no item number, when an item
   file carries an item of another item type than the one asked for, when a file carries no rows, or when it
   carries under 90 percent of the rows the database holds (`minimum-row-ratio`).
3. **Puts the categories file** at `bricklink/category/<capture time>-categories.xml`.
4. **Waits until every category of that file is in the database**, looking every 5 seconds for up to 10
   minutes. An item is linked to its category only when the category is already there.
5. **Puts the item files** at `bricklink/catalog/<capture time>-sets.xml`, `-gear.xml` and `-books.xml`.
6. **Removes its own older files**, keeping the newest two per kind (`keep-files`). A file uploaded by hand is
   never removed.

**Outcomes.**

| Outcome | Meaning |
| --- | --- |
| `COMPLETED` | All four files were put in the bucket |
| `DRY_RUN` | All four were fetched and checked; nothing written |
| `DEFERRED` | The gateway could not work: signed out, recovering, state unknown, busy or unreachable. Nothing written. Not a failed run and not counted as one; the next run tries again. A signed-out gateway has its own alert and is fixed by signing in (gateway runbook) |
| `STOPPED` | A file did not pass a check, or BrickLink answered the gateway with something that is not a catalog (`UNEXPECTED_PAGE`). Nothing written. `message` says which |
| `FAILED` | The gateway is not configured here, refused the request (caller token), or failed; a write failed; or the categories were not in the database in time |

**Switches** (`lego.catalog-capture.bricklink`). `enabled` creates the capture and its endpoint;
`scheduled.enabled` adds the scheduled run (`scheduled.cron`; the default is 05:45 every Sunday, half an hour
after the Rebrickable capture). SANDBOX has both on. The gateway's address and caller token are those of
`lego.bricklink.web-gateway`. PROD has no web gateway yet, so the capture cannot run there.

**Run it by hand.**

```bash
# What would a run do? Fetches and checks the four files; writes nothing. It does ask BrickLink four times.
curl -X POST "$INGRESS/internal/catalog-capture/bricklink"
# A real run.
curl -X POST "$INGRESS/internal/catalog-capture/bricklink?apply=true"
# Is it still running, and how did the last run go? (kept in memory; lost when the pod restarts)
curl "$INGRESS/internal/catalog-capture/bricklink"
```

The result is also logged as `catalog_capture.result source=bricklink_catalog`. The loads then report: the
item files as described in "BrickLink catalog reload", the categories file as in "Catalog file loads".

**Metrics** (label `source="bricklink_catalog"`): the same as the Rebrickable capture. The alert
`CatalogCaptureFailed` covers this source.

## BrickLink catalog reload

The BrickLink catalog (sets, gear, books) and its categories are loaded from XML files of BrickLink's Catalog
Download page. Where the BrickLink catalog capture runs (section above) it fetches and loads them on a
schedule. Elsewhere the loaded copy ages: BrickLink adds items, renames them and changes item numbers. There,
reload by hand when an item BrickLink shows is missing, and before a cutover.

**What a load does.** A file put in the uploads bucket is split into one message per row, and each row is
inserted or updated by its BrickLink item number (`BricklinkCatalogS3EventListener`, `BricklinkCatalogEntryConsumer`,
and the same pair for categories). A load never removes a row.

**What BrickLink no longer lists.** Every row of one file is stamped with the start of that load
(`external_catalog_item.last_seen_at`). When the last row of the file is stored, the load is recorded per item
type (`external_catalog_load`, deployer changeset `2.15.0`). A row of that item type without the stamp is from
then on *no longer listed*: BrickLink renumbered or removed it. Such a row stays, and `noLongerListed` is `true`
on it wherever the catalog item is returned. lego-data-service refuses it for a new link and for a new lot.

- The load is recorded only when every row of the file is stored (`CatalogFileLoadTracker`). Each row
  message carries its file, its position and the number of rows in the file; rows are stored by several
  consumers in no fixed order, and the load is finished when every position is in. While a file is loading,
  no row reads as no longer listed because of it.
- A file that carries less than half of the rows already known for an item type is loaded but not recorded for
  that type. BrickLink's download can be narrowed to one category, and such a file must not mark the rest of
  the item type.
- When a row of an item type cannot be stored, the load is not recorded for that type: the row would wrongly
  read as no longer listed. The report lists the row with its reason. Upload the file again after the cause is
  fixed.
- A file that cannot be read to its end publishes nothing and is reported as rejected.
- Rows loaded before changeset `2.15.0` carry no stamp. They count as listed until the first load of their item
  type after it; that load tells which of them are gone.

**The load report.** Every file ends with one report. The four loads of BrickLink and Rebrickable files share
one mechanism; "Catalog file loads" below describes the other three.

```bash
# Files being loaded now, and the reports of the last loads (kept in memory; lost when the pod restarts)
curl "$INGRESS/internal/catalog-load/bricklink"
```

- `loading` lists the files in progress with rows stored so far. `lastReport` is the newest report and
  `lastReports` the last ten, newest first: sets, gear and books are separate files with a report each.
- A report has the outcome, the file, the load time, the counts (in the file, seen, added, changed, unchanged,
  rejected), and per item type the same counts, whether the load was recorded (and why not), the known items
  and how many are no longer listed. Rejected rows are listed with their reasons, the first 200 of them.
- The report is also logged as `bricklink.catalog.load.result`, at INFO when the outcome is `COMPLETED` and
  it has no notice, and at WARN otherwise. That is the copy that survives a restart.
- `notices` is filled after a gear load, one line each, about the wooden toys (BrickLink keeps its early wooden
  toys under gear). A notice does not change the outcome: the load itself went as reported.
  - `pair 7: BrickLink no longer lists ferry, confirmed for wooden toys entry 330-ferry-1957; offered instead:
    330 (by number)`: a pair you confirmed names an item BrickLink renumbered or removed. Confirm the new
    item and remove the old pair (lego-data-service runbook, "Saying which BrickLink item a wooden toy is").
  - `item 981 (330-ferry-1957): BrickLink no longer lists its item ferry; offered instead: ...`: a wooden toy
    in hand is linked to such an item. Move its link with the catalog link replacement request.
  - `item 982 (330-train-1943) has no BrickLink link; offered: pulltrain6 (confirmed)`: a wooden toy in hand
    is not linked to BrickLink although an item is offered for its entry. The line repeats on every gear load
    until the item is linked.
  - `(confirmed)` is a pair you confirmed; `(by number)` is a suggestion of the number rule, to be checked by
    eye. Nothing is linked or changed for you.
  - A wooden toy with no BrickLink link and nothing offered is not mentioned: it is not sold on BrickLink.

| Outcome | Meaning |
| --- | --- |
| `COMPLETED` | Every row was stored and the load was recorded for every item type |
| `COMPLETED_WITH_PROBLEMS` | The file was loaded, but a row was rejected or the load was not recorded for an item type. The report says which |
| `INCOMPLETE` | Rows stopped arriving before all were stored, for example because the pod restarted. Nothing was recorded. Upload the file again |
| `FILE_REJECTED` | The file could not be read or lists no row. Nothing was loaded |

- A load is given up as `INCOMPLETE` when no row of it arrived for `lego.catalog-load.idle-timeout`
  (15 minutes).
- **Metrics** (label `source="bricklink"`): `catalog_load_job_total{outcome}`, `catalog_load_last_run_failed`
  (1 after `INCOMPLETE` or `FILE_REJECTED`), `catalog_load_last_success_timestamp_seconds`, and
  `catalog_load_entries_current{result}` for `added`, `changed`, `unchanged`, `rejected` and
  `no_longer_listed`.
- The first load after this report was introduced counts every gear and book row as changed: their stored
  address is corrected from the set form (`?S=`) to the form of their item type (`?G=`, `?B=`).

**Procedure by hand**, where the capture does not run or cannot (gateway signed out):

1. Download four XML files from BrickLink's catalog download page, signed in: Categories, and the item catalogs
   Sets, Gear and Books.
2. Upload the categories file to `lego-uploads-<env>` under `bricklink/category/`, through the Silo console.
3. Wait for the log line `Processed <n> Bricklink category entries.` and for the category count to settle (query
   below). A catalog row is linked to its category only when the category already exists, and the link is not
   repaired later, so categories go first.
4. Upload Sets, Gear and Books under `bricklink/catalog/`. The three can go together.
5. Wait for the three reports: `curl "$INGRESS/internal/catalog-load/bricklink"` until `loading` is empty and
   `lastReports` holds one report per file, each `COMPLETED`. About 55,000 rows took 8 minutes in SANDBOX
   (2026-11-30). The log line `bricklink.catalog.load.published` only says a file was read and split.
6. Check the items you reloaded for, by item number.

Any file name works; the key prefix decides the pipeline. Earlier files can stay in the bucket.

```sql
SELECT item_type_code, COUNT(*) FROM external_catalog_item WHERE external_service_id = 2 GROUP BY 1;
SELECT COUNT(*) FROM external_category WHERE external_service_id = 2;
```

**What to expect afterwards**

- **Rows BrickLink dropped stay.** When BrickLink changes an item's number, the new number arrives as a new row
  and the old row remains (`pulltrain3` next to `1735`). The old row is marked no longer listed (see above). An
  item linked to it keeps that link, and its readiness reports `BRICKLINK_ITEM_NO_LONGER_LISTED`; move the link
  to the new row with lego-data-service's `PUT .../catalog-links/{externalCatalogItemId}/replacement`. The
  2026-11-30 reload left 97 such rows. To list them:

  ```sql
  SELECT eci.item_type_code, eci.external_item_key, eci.item_name
  FROM external_catalog_item eci
  JOIN external_catalog_load ecl
    ON ecl.external_service_id = eci.external_service_id AND ecl.item_type_code = eci.item_type_code
  WHERE eci.last_seen_at IS NULL OR eci.last_seen_at < ecl.last_loaded_at;
  ```
- **An item number shared by two item types has one row per type (HOMELAB-186).** BrickLink numbers are
  unique within an item type, and a row here is matched by service, item type and number
  (`uq_external_catalog_item_service_type_key`, deployer changeset `2.14.0`). Eight numbers were shared on
  2026-11-30: `326-1`, `326-2`, `918-1`, `918-2`, `238`, `240`, `6112152` and `2210410`.
  - Before that changeset a row was matched by number alone, and the last file row processed overwrote the
    other, type and name included. A reload after the changeset restores the overwritten rows.
  - Intake and photos must name the item type for such a number (`itemTypeCode`, the `type` keyword).
- The files carry names with HTML entities (`&#39;`) and Danish letters; both arrive correctly.

## Catalog file loads: BrickLink categories, Rebrickable themes and sets

These three loads report as the BrickLink item catalog does ("BrickLink catalog reload"): the four share one
tracker class (`CatalogFileLoadTracker`, one instance per load in `CatalogFileLoads`; HOMELAB-174). The wooden
toys catalog has its own load. A load starts when a file arrives in the uploads bucket, whether the capture put
it or a person did.

| Load | Key prefix | Endpoint | Metric `source` |
| --- | --- | --- | --- |
| BrickLink categories | `bricklink/category/` | `/internal/catalog-load/bricklink-categories` | `bricklink_category` |
| Rebrickable themes | `rebrickable/category/` | `/internal/catalog-load/rebrickable-themes` | `rebrickable_theme` |
| Rebrickable sets | `rebrickable/catalog/` | `/internal/catalog-load/rebrickable-sets` | `rebrickable_set` |

**What a load does.** The file is read to its end, then split into one message per row. Each row is inserted or
updated by its key. Each message carries its file, its position and the number of rows in the file; rows are
stored by several consumers in no fixed order, and the load is finished when every position is in. A load
never removes a row.

```bash
# Files being loaded now, and the reports of the last ten loads (kept in memory; lost when the pod restarts)
curl "$INGRESS/internal/catalog-load/rebrickable-sets"
```

- A report has the outcome, the file, the load time and the counts: in the file, seen, added, changed,
  unchanged, rejected. Rejected rows are listed with their reasons, the first 200 of them.
- It is also logged as `catalog.load.result` (the report names its `source`), at INFO when the outcome is
  `COMPLETED` and at WARN otherwise. That is the copy that survives a restart.
- For Rebrickable sets, `itemTypes` holds one entry, item type `S`, with the same fields as for a BrickLink
  item type: whether the load was recorded (`loadRecorded`, `notRecordedReason`), `knownItems` and
  `noLongerListed`. For categories and themes it is empty.

| Outcome | Meaning |
| --- | --- |
| `COMPLETED` | Every row was stored and, for Rebrickable sets, the load was recorded |
| `COMPLETED_WITH_PROBLEMS` | The file was loaded, but a row was rejected or the sets load was not recorded. The report says which |
| `INCOMPLETE` | Rows stopped arriving before all were stored, for example because the pod restarted. Nothing was recorded. Put the file again |
| `FILE_REJECTED` | The file could not be read or lists no row. Nothing was loaded |

- A load is given up as `INCOMPLETE` when no row of it arrived for `lego.catalog-load.idle-timeout` (15 minutes).
- A file that cannot be read used to be a log line only (`Failed to deserialize S3 event`, which named the wrong
  cause). It is now a `FILE_REJECTED` report and raises `catalog_load_last_run_failed`.
- A row without its key (a category without an id, a set without a number) is rejected. Before, a category
  without an id was stored under the key `null`.

**Sets Rebrickable no longer lists.** The Rebrickable sets load works like the BrickLink item load:

- Every set of one file is stamped with the start of that load (`external_catalog_item.last_seen_at`). When the
  last row is stored, the load is recorded (`external_catalog_load`, service Rebrickable, item type `S`). A
  Rebrickable set without the stamp is from then on *no longer listed*, and `noLongerListed` is `true` on it.
- The load is not recorded when a set could not be stored, or when the file carries less than half of the sets
  already known. The report says so.
- What it changes for a person: lego-data-service refuses a no-longer-listed set as the catalog item of a new
  inventory item and as the replacement of a catalog link. Links that already point at it stay. The readiness
  blocker `BRICKLINK_ITEM_NO_LONGER_LISTED` looks only at a listing's BrickLink link, so a Rebrickable set does
  not raise it.
- Sets loaded before this carry no stamp. They count as listed until the first recorded load; that load tells
  which of them are gone.
- Categories and themes are not recorded: nothing reads a category as no longer listed.

**Metrics.** Per `source`: `catalog_load_job_total{outcome}`, `catalog_load_last_run_failed` (1 after
`INCOMPLETE` or `FILE_REJECTED`), `catalog_load_last_success_timestamp_seconds`, and
`catalog_load_entries_current{result}` for `added`, `changed`, `unchanged`, `rejected` and, for Rebrickable
sets, `no_longer_listed`. The alert `CatalogLoadFailed` reads the failed gauge and the rejected count.

**When was a catalog last loaded whole?** `catalog_last_loaded_timestamp_seconds{catalog,item_type}` holds the
time of the last recorded load of BrickLink sets, gear and books and of Rebrickable sets, read from
`external_catalog_load` every five minutes; 0 when there never was one. Unlike the other load metrics it does
not start again with the pod. The alert `CatalogOverdue` fires when it is too old, whatever the cause: a job
switched off, runs put off for weeks, a load that never finished.

## Operating

**Deploy.**
- A push to a feature branch builds and deploys the SANDBOX preview.
- A merge to `develop` deploys DEV.
- `main` deploys PROD behind a gate.

When lego-data changes too, check that the build used the new lego-data snapshot (the
`lego-data-mybatis-1.1.0-<timestamp>.jar` line in the build log) before a schema drop runs. A feature build can
pick up the previous snapshot.

**Turning a job on** is a profile change plus a deploy. Set both `enabled` and `scheduled.enabled`. For anything
that writes, start with `mode: DRY_RUN` (or `apply: false`), read the logs and decisions, then switch to
`APPLY`. Never set `lego.environment.production=true` outside `application-prod.yml`.

**Credentials** come from `/etc/.credentials`, projected by each environment's ExternalSecret from Infisical (that
environment plus the shared `global` environment, which holds the BrickLink API keys; HOMELAB-76). Locally they come
from `/dev/config`. A missing file fails startup.

Flickr uses two files. `flickr-api-keys.yml` (Global) holds the API application's `flickr.secrets.key` and
`flickr.secrets.secret`, one copy for every environment. `flickr-configuration.yml` (per environment) holds that
environment's Flickr account: `flickr.userId`, `flickr.secrets.token` and `flickr.secrets.tokenSecret`. SANDBOX,
DEV and PROD each publish to their own Flickr account.

**Probes and losing the database.** Liveness (`/actuator/health/liveness`) never looks at the database, so
Kubernetes does not restart the pod because MySQL is away. Readiness (`/actuator/health/readiness`) includes the
`db` check and the image-hosting check. When the database cannot be reached (HOMELAB-10):

- readiness answers DOWN in about 10 seconds, and callers do not queue behind each other;
- Traefik stops routing to the pod after 6 failed checks (about a minute);
- jobs fail their run and try again on their next schedule;
- when the database is back, the pool reconnects on its own and readiness returns to UP within about a minute.
  No restart is needed.

A pod that *starts* while the database is away fails the environment check after about 10 seconds and
Kubernetes restarts it until the database answers.

The limits are in `spring.datasource.hikari` in each `application-<env>.yml`:

| Setting | Value | What it bounds |
| --- | --- | --- |
| `connection-timeout` | 10 s | How long a caller waits for a connection, and so the readiness check |
| `initialization-fail-timeout` | -1 | The pool starts without a first connection. A positive value makes callers start the pool one after another during an outage |
| `validation-timeout` | 3 s | Testing a pooled connection before use. Must stay below `connection-timeout` |
| `data-source-properties.connectTimeout` | 5 s | The MySQL driver opening a socket to a host that does not answer |
| `data-source-properties.socketTimeout` | 30 s | The MySQL driver waiting for a reply. **No single statement may run longer than this**; a longer one fails with `Communications link failure` / `Read timed out`. Raise it here if a legitimate statement needs more |

The price crawler's own pool starts from the same settings. Hikari retires each connection after 30 minutes
(its default `max-lifetime`), well below MySQL's `wait_timeout` of 8 hours. `DatabaseFailFastTest` holds these
settings in place.

**Endpoints.** All are internal and behind cluster access. OpenAPI is at `/swagger-ui/index.html`.

| Endpoint | Does |
| --- | --- |
| `GET /internal/bricklink/pricing/maintenance-report` | Crawl queue by state and the latest failed attempts |
| `GET /internal/bricklink/pricing/data-quality-report` | Priceable listings missing condition, completeness, catalog item, item number or type, BrickLink `idItem`, or box/instructions grade. A catalog item of another catalog than BrickLink counts as a missing catalog item: such a listing is never on the want list, crawled or priced |
| `POST /internal/bricklink/inventory/reconciliation` | Run the reconciliation now (404 when off) |
| `POST /internal/bricklink/inventory/lot-audit` | Run the lot audit now (404 when off) |
| `POST /internal/bricklink/marketplace-sync/description-backfill?apply=false` | See above |
| `POST /internal/catalog-capture/lego-wooden-toys?apply=false&force=false` | Start a capture of LEGO's wooden toys catalog in the background (dry run unless `apply=true`; 409 while one runs; 404 when off) |
| `GET /internal/catalog-capture/lego-wooden-toys` | Whether a capture is running, and the last result |
| `GET /internal/catalog-load/lego-wooden-toys` | The load of a wooden toys capture in progress, and the report of the last one |
| `/internal/image-hosting/...` | See above |

**Watching it.** The Grafana dashboard `lego-data-ingress` has a row per plane. Every job logs one
`*.job.completed` line with its result, and records `<job>_total{outcome}` and `<job>_duration`. Key series:

- `bricklink_pricing_crawl_job_total{outcome}` and `bricklink_pricing_crawl_target_current{state}`, the crawl
  queue. A ban shows as failures rising while successes stay flat.
- `pricing_reprice_decision_total{result}` and `bricklink_pricing_decision_current{status}`.
- `bricklink_marketplace_sync_request{result}`, including `outage_deferred`, and
  `bricklink_marketplace_sync_request_current{state}`.
- `bricklink_pricing_data_quality_gaps_current{gap}`.
- the reconciliation drift and lot-audit violation gauges.

## Diagnosis

| Symptom | Look at |
| --- | --- |
| A listing never gets a decision | `data-quality-report` for its gaps. Then its `want_list_item` row and its `crawl_target` (below). With `require-current-snapshot`, no snapshot means no decision. |
| Decisions are `FAILED` `NO_EXACT_COMPARABLES` / `NO_CURRENT_COMPARABLES` | A thin market for that condition and sub-condition. Price it by hand, or wait for the next crawl. |
| Decisions are `BLOCKED` | `guard_reason_code`. Large moves are spread over runs by the change limit. A block means the move exceeded the guard. |
| Decisions stay `PROPOSED` | Reprice is in `DRY_RUN` (DEV). |
| An `ACCEPTED` decision never applies | Its sync request: status, `attempt_count`, `next_attempt_at`, `last_error_message`. Marketplace sync must be in `APPLY`. |
| A request is `BLOCKED` | The code at the start of `last_error_message`, listed under the marketplace sync safety codes above. Fix the cause. A new decision queues a new request. |
| Requests `FAILED`, `TOKEN_IP_MISMATCHED` or 401 everywhere | The home IP changed, and the IP-bound BrickLink token stopped working. Re-register the IP on BrickLink. Outage handling keeps attempts from being spent meanwhile. |
| Crawl outcome `OUTAGE` every run | BrickLink is down or blocking. Nothing to reset; it resumes on its own. |
| Crawl outcome `BLACKOUT` | Inside the blackout window. Expected. |
| `bricklink.lot_audit.violation` | Move the lot back to the right stockroom by hand, then investigate. |
| `fulfillment.sync_job.apply_suppressed` | Apply was requested outside PROD. Expected; set `apply: false` in that profile. |
| Startup fails on the environment check | The profile and the database disagree. Check the active profiles and the database configuration. If the message says the schema could not be read, the database did not answer within 10 seconds: see the next row. |
| Readiness DOWN with `db` DOWN, `Connection is not available, request timed out` in the log | The pod cannot reach MySQL. Check that the host name in `database-configuration.yml` resolves from the pod to `10.0.2.51`, that MySQL is up on rasppi5-01, and `hikaricp_connections_pending`. It recovers on its own once MySQL answers; see "Probes and losing the database". |
| A statement fails with `Communications link failure` after 30 seconds | It ran longer than `socketTimeout`. See "Probes and losing the database". |

Read-only SQL (connect with the read-only identity; replace the schema with the environment's):

```sql
-- Latest decision per listing, with its guard outcome and sync request
SELECT pd.marketplace_listing_id, pd.pricing_decision_id, pd.created_at, pd.decision_status_code,
       pd.reason_code, pd.guard_status_code, pd.guard_reason_code, pd.previous_price, pd.final_price,
       sr.sync_request_type_code, sr.sync_request_status_code, sr.attempt_count, sr.last_error_message
FROM pricing_decision pd
JOIN (SELECT marketplace_listing_id, MAX(pricing_decision_id) AS pricing_decision_id
      FROM pricing_decision GROUP BY marketplace_listing_id) latest
  ON latest.pricing_decision_id = pd.pricing_decision_id
LEFT JOIN marketplace_listing_sync_request sr ON sr.pricing_decision_id = pd.pricing_decision_id
ORDER BY pd.marketplace_listing_id;

-- The sync queue
SELECT sync_request_status_code, sync_request_type_code, COUNT(*), MIN(next_attempt_at)
FROM marketplace_listing_sync_request
GROUP BY sync_request_status_code, sync_request_type_code;

-- What the shared crawler knows about one item (BrickLink type + number)
SELECT ci.item_type_code, ci.item_number, ct.query_condition_code, ct.target_status_code, ct.next_due_at,
       ct.last_success_at, ct.consecutive_failure_count, ct.last_error_message
FROM marketplace_pricing.canonical_item ci
JOIN marketplace_pricing.crawl_target ct ON ct.canonical_item_id = ci.canonical_item_id
WHERE ci.item_type_code = 'S' AND ci.item_number = '6390-1';

-- Who wants it, and its latest snapshots
SELECT w.environment_code, w.condition_code, w.completeness_code, w.last_confirmed_at
FROM marketplace_pricing.want_list_item w
JOIN marketplace_pricing.canonical_item ci ON ci.canonical_item_id = w.canonical_item_id
WHERE ci.item_number = '6390-1';

SELECT ms.market_snapshot_id, ms.query_condition_code, ms.listing_count, ms.captured_at
FROM marketplace_pricing.market_snapshot ms
JOIN marketplace_pricing.canonical_item ci ON ci.canonical_item_id = ms.canonical_item_id
WHERE ci.item_number = '6390-1'
ORDER BY ms.captured_at DESC LIMIT 5;
```

## Configuration

Defaults live in `application.yml`; each environment's overrides in `application-<env>.yml`. The full key list
and defaults are in these classes (`src/main/java/io/legohunter/ingress/` unless noted):

| Prefix | Class | Notes |
| --- | --- | --- |
| `lego.environment` | lego-data starter | `code`, `production`; checked against the database at startup |
| `spring.datasource.hikari` | HikariCP, bound by the lego-data starter | pool size, UTC sessions, and the timeouts under "Probes and losing the database" |
| `lego.bricklink.pricing.want-list` | `pricing/BricklinkWantListSyncProperties` | |
| `lego.bricklink.pricing.crawl` | `pricing/BricklinkPricingCrawlProperties` | cadence, backoff, blackout, batch size, and `extended-description` (reads through the web gateway) |
| `lego.marketplace-pricing.schema` | lego-data | the shared schema's name (`marketplace_pricing`) |
| `lego.pricing.reprice` | `pricing/RepriceProperties` | mode, batch, hand-off limit |
| `lego.pricing.reprice.algorithm` | `pricing/RepriceAlgorithmProperties` | the formula's levers |
| `lego.pricing.reprice.guard` | `pricing/RepriceGuardProperties` | |
| `lego.bricklink.marketplace-sync` | `marketplace/bricklink/BricklinkMarketplaceSyncProperties` | mode, stockroom, backoff, stale claims |
| `lego.bricklink.inventory-reconciliation` | `marketplace/bricklink/BricklinkInventoryReconciliationProperties` | |
| `lego.bricklink.lot-audit` | `marketplace/bricklink/BricklinkLotAuditProperties` | |
| `lego.bricklink.orders.sync` | `orders/BricklinkOrderSyncProperties` | |
| `lego.fulfillment`, `shipstation.rest` | `io/legohunter/egress/fulfillment/FulfillmentSyncProperties`, `.../config/FulfillmentShipStationRestProperties` | |
| `lego.image-hosting` | `io/legohunter/egress/imagehosting/ImageHostingSyncProperties` | |
| `lego.s3` | `config/storage/S3ClientProperties`, `S3BucketProperties` | |
| `kafka` | `config/kafka/KafkaCustomProperties` | topics and consumer groups |
| `bricklink.rest`, `bricklink.ajax` | the bricklink-rest / bricklink-ajax client libraries | timeouts, AJAX rate limit (keep it on) |

`RepriceConfigurationBindingTest` checks that the SANDBOX and DEV profiles bind the guard and selection settings.
If you rename a key, that test fails rather than the key silently falling back to a default.

## Lightroom photo upload (HOMELAB-134)

The Lightroom Silo publisher uploads photos through this service. Routes under `/internal/photo-upload/`:

| Route | Who calls it | Auth |
|---|---|---|
| `POST /presign` | the plugin, per batch of up to 25 files | access token (`Authorization: Bearer`) |
| `POST /token/refresh` | the plugin, with a refresh token in the body | refresh token; rotates it |
| `GET /token/status` | the plugin, when the Export dialog opens | refresh token in `Authorization`; does not rotate. Answers `state` (valid, expired or revoked) and `refreshExpiresAt` (ISO-8601 when valid, otherwise null) |
| `POST /admin/tokens`, `POST /admin/tokens/revoke` | the owner, from Bruno | `X-Admin-Key` (see below) |
| `GET /batches/{batchId}` | the plugin, after its uploads finish | access token (`Authorization: Bearer`) |

**Batch status (HOMELAB-135).** `GET /batches/{batchId}` returns each file of a batch and its state: `pending`
(not yet decided by ingest), `accepted`, `rejected` (with the reason from ingest), `duplicate`, or `failed`. A file
still `pending` 15 minutes after its batch was presigned is reported as `failed`: its URL expired and nothing
arrived. `complete` is true when no file is still pending. Unknown batches, and batches from another environment,
answer 404. The state is kept in `photo_upload_batch` and `photo_upload_batch_file` (changeset `2.9.0`), which
ingest updates as it decides each file. Recording never stops an ingest: a failed write is logged as
`photo.batch.outcome.failed`.

- A refresh token is retired the moment it is exchanged. A retired token is never accepted again.
- **Reuse revokes the login.** If a retired refresh token is presented again, or two refreshes arrive at the same
  moment with one token, every token of that login is revoked. The plugin then needs a new token. This is logged as
  `refused reason=retired-token-reused` (or `retired-concurrently`) with `revokedFamilyRows`.
- Access tokens last 1 hour and refresh tokens 12 hours, in every environment. A refresh token that is not used for
  12 hours expires, and the plugin then needs a new token.
- A PROD presign needs `"prodConfirmation": "PROD"`, or it is refused with 403.
- Presigned PUT URLs expire after 300 seconds. Files must be `.jpg`/`.jpeg`, at most 10,000,000 bytes, and at most
  25 per request.

**Configuration.** The non-secret settings are in each environment profile (`application-<env>.yml`):
`lego.photo-upload.environment` and `lego.photo-upload.silo-url` (the external Silo endpoint: `api.silo.dev` for
SANDBOX and DEV, `api.silo.prod` for PROD). The upload reuses `lego.s3.access-key` and `lego.s3.secret-key`, the
existing `lcms-ingress-<env>` credentials. The secrets come from the Infisical file `photo-upload-configuration.yml`
(HOMELAB-138), which the profiles import as optional:

```yaml
lego:
  photo-upload:
    token-secret: "..."   # HMAC key for stored token hashes; changing it revokes every token in the environment
    admin-key: "..."      # the admin path's X-Admin-Key; blank turns the admin path off
```

If `token-secret` is blank, every token check fails closed. If `silo-url` is blank, presign answers 503.

**Checks.** The photo-upload security chain (`SecurityConfiguration`, order 1) matches `/internal/photo-upload/**`
only. The actuator and Prometheus paths stay on the existing chain.

## Administer Lightroom publisher tokens (HOMELAB-139)

Use these steps to give the publisher its first token, or to replace a lost one. The requests are in the Bruno
collection `lego-server-configuration/bruno/lcms/photo-upload-admin/`.

**One-time Bruno setup (per environment).** In Bruno, create an environment named `sandbox`, `dev` or `prod` with:

- `photoUploadIngressBase`: `https://lego-data-ingress.<env>.internal.legohunter.io`
- `photoUploadAdminKey`: the value of `admin-key` from the environment's `photo-upload-configuration.yml`. Mark it
  as a **secret** in Bruno, so it is stored in Bruno's secret store and not in the environment file.

Do not commit a Bruno environment file that holds the key.

**Issue a token** (request `01 issue token`):

1. Select the environment, then send `01 issue token`. The body names the publisher: `"tokenName": "owner-laptop"`.
2. Copy `refreshToken` from the response. It is shown once; the response is not stored anywhere.
3. Paste it into the publisher's token field (HOMELAB-136 panel). The plugin keeps it in Lightroom's preferences.
4. Discard the response. Do not paste the token into Jira, chat or a file.

**Revoke a publisher's tokens** (request `02 revoke tokens`): send it for the same `tokenName`. It revokes every live
token of that name in this environment. `revokedRows` tells you how many changed. The plugin then gets a 401 on its
next refresh, so issue a new token (above) and paste it into the plugin.

**Expected responses.**

| Status | Meaning |
|---|---|
| 200 | Done. |
| 400 | `tokenName` is missing or not 1 to 100 letters, digits, dots, dashes or underscores. |
| 401 | The `X-Admin-Key` is missing or wrong. Check the environment's `photoUploadAdminKey`. |
| 404 | The admin path is off: `admin-key` is blank in the environment's secret. |

**Notes.** Each call logs `photo_upload.admin action=issue|revoke`, the environment and the token name. Neither the
token nor the key is logged. The admin key and the token-secret are different values: never reuse one for the other.

**Open:** the admin path issues tokens for a name you choose. There is no list of issued tokens yet.
