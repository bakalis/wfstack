# Smoke test

Before each release, on Windows with Docker Desktop and on an Apple Silicon Mac. Use the released
app image, not the JAR. No Java is needed for the tool itself; `publish.sh` needs Maven and a JDK.

`wfstack` below means the program inside the unpacked app image:

| OS | Program |
| --- | --- |
| Windows | `wfstack\wfstack.exe` |
| macOS | `wfstack.app/Contents/MacOS/wfstack` |
| Linux | `wfstack/bin/wfstack` |

Prepare: in `samples/`, run `./publish.sh` and turn on the admin consoles as `samples/README.md`
describes. Run everything from `samples/`.

| # | Do | Expect |
| --- | --- | --- |
| 1 | `wfstack --version` | The version being released |
| 2 | `wfstack validate` | "is valid" |
| 3 | `wfstack plan` | 3 containers; the right local repository path |
| 4 | `wfstack up` | 3 rows with `OK` and a working datasource |
| 5 | Open the three URLs of the table | "ok", and "database ok" |
| 6 | Open an admin console and log in | The console's start page |
| 7 | `wfstack up` again | Nothing is built; done in seconds |
| 8 | `wfstack logs billing -f`, then Ctrl+C | The log; the command stops, the server does not |
| 9 | `wfstack redeploy billing` | One row with `OK` |
| 10 | `wfstack up --dev`, attach a debugger to port 8787 | 3 rows with `OK`; breakpoints work |
| 11 | `wfstack status` in an old console window, and with `--no-color` | A readable table |
| 12 | Start any program on port 8080 after `wfstack down`, then `wfstack up` | An error that names port 8080 |
| 13 | `wfstack --offline up --locked` without network, port 8080 free again | Works from the cache |
| 14 | `wfstack down` | No containers left |

| Date | Version | OS, Docker product | Result |
| --- | --- | --- | --- |
