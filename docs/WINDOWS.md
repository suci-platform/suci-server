<!-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE. -->
# Sūci Server on Windows

> **Not yet tested on Windows by us.** Sūci is built to run on Linux and on Windows (Windows 10/11 and Windows Server 2022 or later, x64).
> The scripts and code paths below were written for Windows but have only been run on Linux so far. Please report what does not work.

## 1. What to install

| Need | Version | Notes |
|---|---|---|
| JDK | 25 (x64) | Any OpenJDK 25 build (Eclipse Temurin, Microsoft, Oracle). Set `JAVA_HOME`; the scripts use `%JAVA_HOME%\bin\java.exe`, else `java` on the `PATH`. |
| PostgreSQL | 17 | The EDB installer. It ships `ltree` and `btree_gin` (contrib). |
| pgvector | 0.8 or later | No stock Windows binary: build it, or run PostgreSQL in Docker Desktop (below). |
| pg_textsearch | not needed | It has no Windows build, and the schema creates it only where the server preloads it; search does not use it. |
| Python and uv | Python 3.12+, uv | Only for the console (suci-ui) and the optional ML worker (suci-ml). |
| Git | 2.40+ | With long paths on (section 2). Each repository's `.gitattributes` keeps text files LF and `*.cmd`/`*.ps1` CRLF, whatever `core.autocrlf` says. |

### PostgreSQL with pgvector

**Either** build pgvector with the EDB server, following pgvector's README ("Windows"): open the *x64 Native Tools Command Prompt for VS*
(Visual Studio Build Tools with C++), then, as Administrator:

```bat
set "PGROOT=C:\Program Files\PostgreSQL\17"
cd %TEMP%\pgvector
nmake /F Makefile.win
nmake /F Makefile.win install
```

**Or** run the database in Docker Desktop (WSL 2 back end) with the platform's image, which has pgvector already (built from the
suci-platform repository; `pgvector/pgvector:pg17` works too):

```bat
docker build -t suci-platform/postgres:17 suci-platform\postgres
docker run -d --name suci-pg -p 5432:5432 -e POSTGRES_PASSWORD=change-me -v suci-pg:/var/lib/postgresql/data suci-platform/postgres:17
```

Then build the Card Catalog from the one schema file, as on Linux:

```bat
createdb -U postgres suci
psql -U postgres -v ON_ERROR_STOP=1 -d suci -f db\suci-schema.sql
```

## 2. Prepare Windows

- **Long paths.** Lake and Maven paths can pass 260 characters. As Administrator:
  `reg add HKLM\SYSTEM\CurrentControlSet\Control\FileSystem /v LongPathsEnabled /t REG_DWORD /d 1 /f`, then `git config --global core.longpaths true`.
- **Defender exclusions.** Real-time scanning of every Edition file the lake writes, and of the 471 MB model joined at start, slows the server
  and can hold a file open while Sūci replaces it. As Administrator, exclude Sūci's folders (adjust to your settings):

  ```powershell
  Add-MpPreference -ExclusionPath 'C:\ProgramData\Suci\lake'           # [lake.editions] root
  Add-MpPreference -ExclusionPath 'C:\ProgramData\Suci\cache\models'   # suci.search.embed.cache-dir
  Add-MpPreference -ExclusionPath 'C:\ProgramData\Suci\tmp'            # Sūci's own temporary folder
  ```

- **One folder for Sūci.** Choose a home, for example `C:\ProgramData\Suci`, and give only the account that runs the server write access to
  it. Where POSIX permissions are not supported Sūci relies on the folder's ACL (key files) or makes files read-only (lake files).

## 3. Build

```bat
cd java
mvnw.cmd clean install
```

## 4. Run

```bat
set SUCI_HOME=C:\ProgramData\Suci
bin\suci-server.cmd -Dsuci.settings.file=C:\ProgramData\Suci\base.ini,C:\ProgramData\Suci\secrets.ini
```

or in PowerShell (quote `-D` options: PowerShell otherwise splits them at the first dot):

```powershell
$env:SUCI_HOME = 'C:\ProgramData\Suci'
.\bin\suci-server.ps1 '-Dsuci.settings.file=C:\ProgramData\Suci\base.ini,C:\ProgramData\Suci\secrets.ini'
```

Both do what `bin/suci-server` does on Linux:

- **Temporary files** go to Sūci's own folder, never `%TEMP%`: `SUCI_TEMP_DIR` if set (kept as it is), else `%SUCI_HOME%\tmp` (emptied at each
  start). It is passed as `-Djava.io.tmpdir`, which the JVM reads only at start. Started any other way, the server warns when
  `java.io.tmpdir` is the system's folder (`%TEMP%`, `%TMP%`, `%LOCALAPPDATA%\Temp`, `%SystemRoot%\Temp`, `/tmp`, `/var/tmp`).
- **JAVA_OPTS** is added before the server's options; `--enable-native-access=ALL-UNNAMED` lets ONNX Runtime load without a warning.
- **The model**: check out `suci-models` beside `suci-server`; the launchers then use it when `suci.models.dir` (`SUCI_MODELS_DIR`) is not set.
  With `SUCI_SERVER_JAR` set, the `models` folder beside that jar.

Administration: `bin\suci-admin.cmd <command>` (build it once with `mvnw.cmd -pl suci-admin package`), with the same temporary folder rule
(not emptied, since a running server may use it). Model pieces: `bin\suci-model-cut.cmd`.

To run the server as a Windows service, wrap `bin\suci-server.cmd` with a service manager such as WinSW or NSSM, with `SUCI_HOME` set in its
environment.

## 5. What differs on Windows

- The PDF reader runs in a child JVM with an empty environment except `SystemRoot`, `WINDIR`, `TEMP` and `TMP`, which a Windows JVM needs;
  its crash file goes to `NUL`.
- Files the lake replaces go through one retrying replace, since Windows refuses to replace a file another process holds open.
- **Linux-only by design:** the scale bench (`java/suci-eval/bin/bench.sh`: bash, `nice`, `heavy.sh` and a bench container), `cluster-kit`
  (suci-platform) and the container images. On Windows run single test classes with `mvnw.cmd ... -Dtest=...` instead.

## 6. Hosted models (Sprint 15)

The settings are those of [CONFIGURATION.md](CONFIGURATION.md), "Hosted models"; with none, nothing leaves the host. The connection is the JDK's
own HTTP client, with no native code. On Windows:

- Write file paths with forward slashes: `ca-file=C:/ProgramData/Suci/tls/bank-ca.pem`. The same for `client-cert-file`, `client-key-file`,
  `api-key-file` and `owner-public-key-file`.
- Certificates and the client key are PEM files. A CA in the Windows certificate store is not read: export it as Base-64 and name it in `ca-file`.
- Keep `secrets.ini` and any key file in a folder only the server's account can read (its ACL; there are no POSIX permissions).
- A key may instead be an environment variable of the server's account or service: `set SUCI_SEARCH_EMBED_HOSTED_API_KEY=...`. Do not put it
  in a script that others can read.
- A proxy is not taken from Windows' own settings: name it in `proxy=host:port`.
