#!/bin/bash
# mingw-example build script (Linux host)

set -e

echo "=== mingw-example build ==="

# Check for mingw-w64 gcc
if ! command -v x86_64-w64-mingw32-gcc &> /dev/null; then
    echo "Error: x86_64-w64-mingw32-gcc is not installed."
    echo "Install: sudo apt install mingw-w64"
    exit 1
fi

# Compile
echo "Compiling dodger.c..."
x86_64-w64-mingw32-gcc -O2 -o dodger.exe dodger.c -lgdi32 -luser32 -lwinmm -mwindows

if [ -f dodger.exe ]; then
    echo "=== Build complete: dodger.exe ($(du -h dodger.exe | cut -f1)) ==="
    echo ""
    echo "Run: MobileStudio > Tools > Exe Runner > select dodger.exe > Run"
    echo "Or run directly with Wine: wine dodger.exe"
else
    echo "=== Build failed ==="
    exit 1
fi
