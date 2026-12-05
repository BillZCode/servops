#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST_DIR="$ROOT_DIR/dist"
APPDIR="$DIST_DIR/ServOps.AppDir"

cd "$ROOT_DIR"

pyinstaller \
  --noconfirm \
  --clean \
  --onefile \
  --name servops \
  --paths "$ROOT_DIR" \
  --add-data "$ROOT_DIR/public:public" \
  --hidden-import server \
  --hidden-import agent \
  "$ROOT_DIR/desktop-app/servops_desktop.py"

rm -rf "$APPDIR"
mkdir -p "$APPDIR/usr/bin" "$APPDIR/usr/share/icons/hicolor/scalable/apps"

cp "$DIST_DIR/servops" "$APPDIR/usr/bin/servops"
chmod +x "$APPDIR/usr/bin/servops"
cp "$ROOT_DIR/desktop-app/servops.desktop" "$APPDIR/servops.desktop"
cp "$ROOT_DIR/public/icon.svg" "$APPDIR/servops.svg"
cp "$ROOT_DIR/public/icon.svg" "$APPDIR/usr/share/icons/hicolor/scalable/apps/servops.svg"

cat > "$APPDIR/AppRun" <<'EOF'
#!/usr/bin/env bash
HERE="$(dirname "$(readlink -f "${0}")")"
exec "$HERE/usr/bin/servops" "$@"
EOF
chmod +x "$APPDIR/AppRun"

APPIMAGETOOL="${APPIMAGETOOL:-appimagetool}"
ARCH=x86_64 "$APPIMAGETOOL" --appimage-extract-and-run "$APPDIR" "$DIST_DIR/ServOps-Linux-x86_64.AppImage" \
  || ARCH=x86_64 "$APPIMAGETOOL" "$APPDIR" "$DIST_DIR/ServOps-Linux-x86_64.AppImage"

chmod +x "$DIST_DIR/ServOps-Linux-x86_64.AppImage"
echo "Built $DIST_DIR/ServOps-Linux-x86_64.AppImage"
