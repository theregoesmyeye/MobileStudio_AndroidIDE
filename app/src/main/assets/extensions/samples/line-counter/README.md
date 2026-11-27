# Line Counter

A code extension that counts the lines in a file when it is saved and shows the total in a toast.

Use it as a sample that flows through the full lifecycle of the MobileStudio extension API, to verify build → install → run
in one pass.

## Behavior

- Responds to the `onFileSave` hook.
- Counts total lines / code lines / comment lines (`//`, `/* */`, `#`) / blank lines separately.
- Does not touch files outside the project (e.g. the app data browser).

## Required Permissions

| Permission | Reason |
|---|---|
| `project.read` | Read the saved file's contents |

`showToast` does not require a separate permission.

## Install and Run

In the app, tap **Extensions → Build .msext** and select this project;
`javac → d8 → classes.dex` then runs automatically and the extension is packaged.

At install time, the permission approval dialog, the verified SHA-256 pin, and the `entryPoint` ↔ `classes.dex`
consistency check must pass in order.

## Lifecycle Hooks

This extension uses only `onFileSave`. The hooks MobileStudio fires are
`onEnable`, `onDisable`, `onUninstall`, `onProjectOpen`, `onProjectClose`,
`onBuildStart`, `onBuildFinish`, `onFileOpen`, `onFileSave`, `onShutdown`
— 10 in total. All hooks run on the single `ExtensionDispatch` background thread
with exception isolation, so even if an extension crashes, the IDE does not stop.

## Build (Host)

```sh
./build.sh            # javac + d8 + zip -> examples/line-counter-v1.0.0.msext
```

Required tools: JDK, `android.jar`, and `d8` from the Android SDK build-tools. The extension API
stub jar used by the app (`app/src/main/assets/extensions/extension-api.jar`) is used as the classpath.
It is for compilation only and is not loaded at runtime — `PathClassLoader` always looks up the app-side
interface first.
