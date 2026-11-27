# mingw-example - Simple GUI game (Windows)

This project is a simple GUI game you can run from MobileStudio's **Tools > Exe Runner**.

## Game

**Dodger** - Move the player (blue bar) with the arrow keys (←/→) to dodge falling obstacles (red squares).

- +10 points for every obstacle dodged
- Touching an obstacle ends the game (press Space to restart)

## How to build

### Linux host (mingw-w64 cross-compile)

```bash
# Install mingw-w64 (Ubuntu/Debian)
sudo apt install mingw-w64

# Compile
x86_64-w64-mingw32-gcc -O2 -o dodger.exe dodger.c -lgdi32 -luser32 -lwinmm -mwindows
```

### Windows host (MinGW)

```bash
gcc -O2 -o dodger.exe dodger.c -lgdi32 -luser32 -lwinmm -mwindows
```

## Run in MobileStudio

1. Launch the MobileStudio app
2. Select **Tools > Exe Runner**
3. Make sure the `dodger.exe` file is in the `toolchain/exe-runner/` directory
4. Click the **Run** button
5. The game runs via Wine + X11 (an X server must be running)

## Files

| File | Description |
|------|------|
| `dodger.c` | Game source code (Win32 API + GDI) |
| `dodger.exe` | Compiled Windows executable (PE32+, x86-64) |
| `build.sh` | Script that compiles with mingw on Linux |
