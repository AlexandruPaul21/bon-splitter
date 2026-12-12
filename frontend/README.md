# Bon Splitter frontend

Private, single-organizer receipt splitter built with Angular 17 and PrimeNG 17. Requires Node.js 18.13+ (or Node 20/22) and npm.

```bash
npm ci
npm start
```

Open `http://localhost:4200`. The Angular dev server proxies `/api` to `http://localhost:8080` by default. If your API listens elsewhere, change the `target` in `proxy.conf.json`. For production, deploy the `dist/tally-receipts-frontend/browser` build under the same origin as the API (or route `/api` to the backend). Cookie session and CSRF requests use same-origin URLs.

```bash
npm test
npm run build
```

The UI calls `GET /api/auth/csrf` before every POST, PUT, or DELETE, and sends the returned token in its specified header. Drafts can be created with an image/PDF multipart `file` or with an empty multipart body; incomplete drafts can be saved and resumed. When the backend reports AI configured (`GET /api/extraction/ai-status` → `{configured:true}`), the upload dialog offers a *Standard OCR* vs *AI extraction* choice; picking AI appends `mode=ai` to the multipart form, and the choice persists in `localStorage`. Receipt totals and amount shares are sent as integer cents; percentage shares are sent as integer basis points. In the receipt editor, manually typed share amounts become *fixed* (highlighted, with a per-person reset) while the rest of the price is redistributed equally — largest-remainder, cent-exact — among the remaining auto-assigned people via `allocateRemaining()` in `money.ts`; the same applies to the manual whole-receipt discount split, and over-allocating leaves the auto people at 0 until validation is satisfied. Only confirmed receipts are included in balances. Receipt files are retrieved as authenticated blobs instead of embedding public URLs.
