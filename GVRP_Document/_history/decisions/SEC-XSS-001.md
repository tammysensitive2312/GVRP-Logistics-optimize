# SEC-XSS-001 — Escape API-sourced text in Leaflet popups, tooltips, and divIcons

**Problem.** API-provided strings (depot/order/zone names) interpolated into Leaflet HTML strings posed a stored/reflected DOM XSS risk (`SEC-015`).

**Decision.**

- Added shared `escapeHtml` utility (`html.utils.ts`, `html.utils.spec.ts`) and escaped all API-sourced text rendered in `MarkerService`, `MapService`, and `ZoneMapComponent` (`marker.service.xss.spec.ts`, `map.service.xss.spec.ts`, `zone-map-xss.component.spec.ts`).
- Closes `SEC-015` in `docs/security/SECURITY_CHECKLIST.md`.

**Date.** Closed 2026-11-04 (version `9de8643`, state `done` rev 7, last work-item commit `b3e5253`).

**Source.** `work-items/SEC-XSS-001/` (deleted): `closure.md`, `verification.md`, `design.md`.

**Still valid in this documentation.** `02-system-design/04-security-and-tenancy.md`, `03-basic-design/D03-orders/README.md`, `03-basic-design/D07-lez/README.md`.

**Limitations recorded at closure.** Content-Security-Policy header was not added (hardening follow-up). `location-picker` displays coordinates only and required no change.
