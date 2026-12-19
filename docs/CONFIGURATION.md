<!-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci. Proprietary: see LICENSE. -->
# Configuration

Sūci manages its settings exactly as Drishti does. There are two programs, and each has its own configuration:

| Program | Bundled file | Local override (git-ignored) | Environment form | Argument form |
|---|---|---|---|---|
| Server (Java, port 19490) | `java/suci-app/src/main/resources/application.yaml` (inside the jar) | `application.local.yaml` in the install folder (`suci.home`) | `SUCI_CLUSTER_HEARTBEATSECONDS=2` (relaxed) or a named placeholder (`SUCI_DB_URL`) | `--suci.cluster.heartbeat-seconds=2` |
| Console (Python, port 19480) | `suci-ui/config/application.yaml` | `suci-ui/config/application.local.yaml` | `SUCI_CONSOLE__AUTH__RECHECK_SECONDS=5` | `--auth.recheck_seconds=5` |

Sūci uses the 19xxx ports; Drishti keeps 17480 (console), 17580 (QA console) and 18480 (server), so both can run on one machine.

## Precedence

Lowest to highest; a later layer wins. Both programs use the same order:

```
application.yaml  <  application.local.yaml  <  Admin override rows  <  settings files  <  environment variables  <  --arguments
```

- **Placeholders.** `${NAME:default}` in `application.yaml`: the first of an argument, a system property (so a settings file entry) or an
  environment variable named `NAME`, else the default. `${db.catalog.url:${SUCI_DB_URL:...}}` reads a named resource first, then the variable.
- **Admin override rows** are settings an administrator changed in Admin > Configuration and a second administrator approved
  (`config_overrides`, through `admin_changes`, four eyes). They are never a file. They replace the files' value but never a launch
  setting: a settings file, a `-D`, a variable or an argument still wins. Server keys (`suci.*`) are read at the next start; console keys
  (`console.*`) reach every console at its next start. A reset ends the row and the file's value holds again; earlier values are kept.
  A row may never set where the node or its database is, who may sign in, the profile, or any secret.
- **Settings files.** `-Dsuci.settings.file=/etc/suci/base.ini,/etc/suci/secrets.ini` (server) and `--settings` with the same paths
  (console). Full absolute paths only, never searched for; a later file wins; an explicit `-D` beats every file. One `key=value` per line;
  `#` and `;` start comments. A section with a dot (`[db.catalog]`) prefixes its keys; one without (`[roots]`) is a label. The server takes
  the `suci.*`, `db.*` and `lake.*` keys; the console takes the `console.*` keys (without the prefix) and the shared `suci.profile`.
  Examples: `config/settings.examples/{base,dev,secrets}.ini`.
- **Named resources.** `[db.catalog]` (url, user, password) moves the database; `[lake.editions]` (root) moves the lake.
- **Secrets** live only in `secrets.ini` (given last), the environment, or a file twin: `password-file=/run/secrets/db` (server,
  `<key>-file`) or `auth.token_secret_file=...` (console, `<key>_file`), whose first line is the secret. A key naming a password, secret,
  token, credential or key is shown as `••••` in the start's log and in Admin.

## Seeing what is in effect

`GET /api/v1/admin/settings` (an administrator) lists every `suci.*` setting with its value and where it came from: `argument`,
`settings file /etc/suci/base.ini`, `system property (-D)`, `environment`, `Admin override row`, `application.local.yaml`,
`application.yaml via environment SUCI_DB_URL`, or `application.yaml`. Secrets show as `••••`. The start's log lists each settings file
and its keys, secrets masked.

## The profile

`suci.profile` (`SUCI_PROFILE`; the console reads the same name from a shared settings file). Blank is development. `production` refuses
to start when sign-in is off, the token secret is short, the console's cookie is not HTTPS-only, the console names no server, or the
development administrator still signs in with its published password.

## The development administrator

On the first start with no account that has a password, the server creates **`suchi-dev-admin`** with the password
**`suchi-dev-admin123`** (as Drishti's `drishti-dev-admin`). It holds system-admin, library-admin, curator and compliance-officer over the
whole installation. Several nodes starting at once create it once. Change its password before any shared use. It is never created
under the production profile (`suci.identity.seed-admin`, `SUCI_SEED_ADMIN=false` to turn it off; `SUCI_SEED_USERNAME` and
`SUCI_SEED_PASSWORD` choose your own first administrator instead).
