# Rate limiting — handover

Who this is for: the ISMD team taking over the tool. The backend's own rate limiter is built and tested
but not merged. Merging it, and deciding when to switch it on, is yours. This page says where the work is,
how to merge it and where the operating guide is.

## What exists today

| Layer | Where | Status |
|---|---|---|
| WAF rule `RateLimitPerClientIp` | App Gateway (`ismd-infrastructure`, `waf_policy.tf`) | On: 600 requests per minute per client IP |
| Backend limiter (Bucket4j) | branch `feat/rate-limit-when-nginx-deprecated` in **tool-backend** | Built, not merged |
| `X-Forwarded-For` forwarding | branch `feat/rate-limit-when-nginx-deprecated` in **tool-frontend** | Built, not merged |

The backend limiter counts requests per user (signed in) or per client IP (anonymous) in endpoint groups. Its
defaults cover e-Sbírka (`/api/eli/**`), concept resolution (`/api/ontology/concepts/resolve`) and search
(`/api/search/**`, NKD, NKOD, RPP search); its main purpose is to protect the shared e-Sbírka REST key, whose
rate limit all environments share. It runs on every endpoint, so after the merge everything about it is set by
environment variables: mode, trusted proxies, the budget and period of each group, the paths of a group, and new
groups. No code change is needed. After merging it is **off** (`RATE_LIMIT_MODE=OFF`), so a merge changes
nothing at runtime.

## 1. Merge the backend branch

Branch: `feat/rate-limit-when-nginx-deprecated`. It adds the `ratelimit` package, the `RATE_LIMITED` (429)
error code, the filter in all three security chains, the Bucket4j dependency, the `rate-limit.*` properties,
tests and the operating guide `docs/RATE_LIMITING.md`.

`dev` up to `0c1b5ff2` (2026-12-18) is merged into the branch; on that state `./mvnw verify` passes (4877
tests, 0 failures, coverage gate met). If `dev` has moved on since, merge it into the branch again and run
`./mvnw verify`. Files where a conflict is likely, each side having appended a block at the same place (keep
both blocks):

- `src/main/resources/application.properties`: the `rate-limit.*` block at the end.
- `docs/ENVIRONMENT_VARIABLES.md`: the "Rate Limiting (Optional)" section, which belongs after the Fuseki
  section.

Watch for `@WebMvcTest` slices: the filter is created inside `SecurityConfig`, so a new constructor dependency
of `SecurityConfig` or of the filter has to be available in those slices too.

After merging, delete this page and point the "Rate limiting" rows in
[SEARCH_FEATURE_ARCHITECTURE.md](SEARCH_FEATURE_ARCHITECTURE.md) at `RATE_LIMITING.md`.

## 2. Merge the frontend branch

Branch: `feat/rate-limit-when-nginx-deprecated` in tool-frontend (one commit, `93b1a41`, six lines in
`src/app/api/backend/[...path]/route.ts`). The frontend proxy passes the browser's `X-Forwarded-For` on to the
backend. It merges into `dev` without conflicts.

Without it, the backend sees the frontend as the caller of every anonymous request and all anonymous users
share one budget. Deploy it before switching the limiter to `LOG` or `ENFORCE`.

## 3. Switch it on

Follow `docs/RATE_LIMITING.md` (it comes with the backend branch), section "Switching it on". In short:

1. Find the addresses of the proxies in front of the backend (App Gateway public IP; the nginx egress IPs
   while nginx is in place).
2. Set `RATE_LIMIT_MODE=LOG` and `RATE_LIMIT_TRUSTED_PROXIES` (the private ranges plus those addresses) on the
   backend container app. This is an environment-variable change in `ismd-infrastructure`; no new image is
   needed.
3. Check in the backend log that the resolved caller is the real client IP, not a proxy.
4. Watch the `Rate limit would reject` lines for a week; raise a group's budget if real users show up.
5. Set `RATE_LIMIT_MODE=ENFORCE`.

Counters are kept in memory, so limits are exact only while the backend runs as one replica.

## 4. Change what is limited

`docs/RATE_LIMITING.md`, section "Changing the groups". Any endpoint, with or without login, can be put in a
group by environment variables, for example:

```
RATELIMIT_GROUPS_UPLOAD_PATHS=/api/ontology/upload
RATELIMIT_GROUPS_UPLOAD_LIMIT=10
RATELIMIT_GROUPS_UPLOAD_PERIOD=1m
```

Settings are read at startup: a change needs a new revision, not a new image. Groups are counted in memory,
per replica; limits across several replicas would need a shared store, which is a code change.

## 5. When nginx is retired

`docs/RATE_LIMITING.md`, section "When nginx is retired": switch the WAF rule to group by `ClientAddr`,
drop the nginx addresses from `RATE_LIMIT_TRUSTED_PROXIES`, and handle bare `/`, which the WAF then blocks.
No backend or frontend code change is needed.
