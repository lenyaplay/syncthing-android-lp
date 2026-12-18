## How tests are implemented

### How syncthing run syncthing process on host

![Syncthing process running by gradle task.png](images/syncthing-run-task.png)

Syncthing when start create two processes monitor process and child process. 
Monitor can restart child process if child process failed.

Also, environment flag `STNORESTART` make nothing. Discussion in:
- https://github.com/syncthing/syncthing/issues/5786
- https://github.com/syncthing/syncthing/issues/6440
- And less related but useful to understand: https://github.com/syncthing/syncthing/issues/7042


## Some commands:

Build host binary

```bash
./gradlew :syncthing:buildHost --info
```

Build Android .so libs for all 4 archs

```bash
./gradlew :syncthing:buildNative --rerun-tasks --info
```

Check that we can run syncthing in host. Need for some tests

```bash
./gradlew :app:startHostSyncthing
```

Generate config.xml and certs (cert.pem, key.pem) for host

```bash
.\syncthing\build\syncthing-host-bin\syncthing.exe generate --home=app/src/androidTest/host-config
```

Generate config.xml and certs (cert.pem, key.pem) for android tests

```bash
.\syncthing\build\syncthing-host-bin\syncthing.exe generate --home=app/src/androidTest/assets/android-config
```

##### Windows PowerShell commands to view running syncthing processes on host:

Show current reversed ports:

```bash
adb reverse --list
```

View all syncthing processes:

```bash
Get-Process syncthing -ErrorAction SilentlyContinue | Select-Object Id, Path
```

View all syncthing processes in tree:

```bash
Get-CimInstance Win32_Process -Filter "Name = 'syncthing.exe'" | Select-Object ProcessId, ParentProcessId, CommandLine | Format-Table -Wrap
```

Kill syncthing processes was runed after tests if not killed automatically.
Need to run from project root folder:

```bash
Get-Process syncthing -ErrorAction SilentlyContinue | Where-Object { $_.Path -like "*\syncthing-android\syncthing\build\syncthing-host-bin\*" } | Stop-Process -Force
```

Show app /data folder on device. Debug version
```bash
adb shell "run-as com.github.catfriend1.syncthingfork.debug ls -la files"
```

Show files folder in Autotest version, need run until test remove app:
```bash
adb shell "run-as com.github.catfriend1.syncthingfork.autotest ls -la files"
```