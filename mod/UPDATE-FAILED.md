# Minecraft 26.4: the update build failed

Loader 0.20.1, Fabric API 0.169.2+26.4. Make `./gradlew build` and `./gradlew runProductionClientGameTest` pass for
this version (pass `-Pminecraft_version=26.4 -Ploader_version=0.20.1 -Pfabric_api_version=0.169.2+26.4`) without breaking the
versions already in versions.json, then delete this file and open a pull request to main.

## The end of the build log

```
Starting a Gradle Daemon (subsequent builds will be faster)

> Configure project :
Fabric Loom: 1.19.4
gradle/actions: Writing build results to /home/runner/work/_temp/.gradle-actions/build-results/try-1796767036078.json

FAILURE: Build failed with an exception.

* What went wrong:
A problem occurred configuring root project 'open-npc'.
> Failed to setup Minecraft, java.lang.NumberFormatException: For input string: "3-mojang"

* Try:
> Run with --stacktrace option to get the stack trace.
> Run with --info or --debug option to get more log output.
> Run with --scan to get full insights from a Build Scan (powered by Develocity).
> Get more help at https://help.gradle.org.

BUILD FAILED in 8s
```
