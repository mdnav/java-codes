# SignalOps — Notification Delivery Analytics Dashboard

Program 258 in the notification workflow series.

A responsive React + Vite dashboard for the read-only analytics API introduced in Program 257. It displays workflow volume, delivery outcomes, provider summaries, retry-attempt distribution, and SLA alert groupings.

## Requirements

- Node.js 18+ (a current LTS release is recommended)
- npm
- PostgreSQL and the Program 254 / 256 notification schema
- Program 257 Spring Boot analytics API running and reachable from the browser

## Start the dashboard

```bash
cd notification-analytics-dashboard
npm install
npm run dev
```

Open the local URL printed by Vite (normally `http://localhost:5173`).

## Configure the API

By default, the dashboard calls `http://localhost:8080`. To use another API base URL, create `.env.local` in this directory:

```dotenv
VITE_API_BASE_URL=http://localhost:8080
```

Restart Vite after changing environment variables. Do not put server secrets or database credentials in a Vite environment variable: values prefixed with `VITE_` are exposed to browser code.

## Configure the Spring Boot backend

Set the analyst credentials required by Program 257:

- `APP_ADMIN_USERNAME`
- `APP_ADMIN_PASSWORD_BCRYPT` — a BCrypt password hash, not a plaintext password.

Set `DASHBOARD_ORIGIN` to the exact browser origin hosting this dashboard. For local Vite development, the default is `http://localhost:5173`. For deployment, configure the actual HTTPS origin. The backend's restricted CORS configuration allows only that origin and the required read-only methods and headers.

The dashboard's **API credentials** dialog sends HTTP Basic authentication to the analytics endpoints. Use HTTPS outside local development. Credentials are held in page memory and are not written to local storage, but HTTP Basic credentials are sent with each API request.

## API endpoints used

All requests include the selected `days` query parameter (7, 30, 90, 180, or 365):

| Endpoint | Purpose |
|---|---|
| `GET /api/notification-analytics/overview` | KPI totals and sent rate |
| `GET /api/notification-analytics/daily` | Daily workflow counts |
| `GET /api/notification-analytics/providers` | Provider outcome summary |
| `GET /api/notification-analytics/attempts` | Workflow attempt-count distribution |
| `GET /api/notification-analytics/sla` | SLA alert severity and status summary |

## Production build

```bash
npm run build
npm run preview
```

Vite writes the production bundle to `dist/`. Deploy that directory to a static web host and set the backend's `DASHBOARD_ORIGIN` to the deployed site origin.

## Metric interpretation

- The reporting window filters workflows by their `created_at` timestamp.
- `sentRatePercent` is calculated from workflow states SENT, UNKNOWN, RETRY_REQUIRED, and DEAD_LETTER_REQUIRED. It is not a provider-confirmed delivery receipt rate.
- RETRY_REQUIRED and DEAD_LETTER_REQUIRED represent handoff states; they do not prove that a retry or dead-letter operation completed.
- Provider performance is grouped by the provider selected for each workflow. It is not an SMTP latency, uptime, or deliverability measurement.
- Attempt distribution uses the workflow `attempt_count` field.
- SLA alerts are grouped by severity and current status.

## Security and operational notes

- The dashboard is read-only: it does not dispatch, retry, cancel, or reconcile notifications.
- Keep the API behind HTTPS and appropriate network controls.
- Use a dedicated analyst account and rotate its credentials.
- Do not expose database credentials or BCrypt hashes to the frontend.
- For production, add tenant-level authorization and consider a read replica or analytics warehouse for large datasets.
