deps="${XDG_CACHE_HOME:-$HOME/.cache}/maimap-export"
gson="$deps/gson-2.10.1.jar"
mkdir -p "$deps"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
if [[ ! -f "$gson" ]]; then
    curl -fsSL --retry 2 https://libraries.minecraft.net/com/google/code/gson/gson/2.10.1/gson-2.10.1.jar -o "$work/gson.jar"
    echo "4241c14a7727c34feea6507ec801318a3d4a90f070e4525681079fb94ee4c593  $work/gson.jar" | sha256sum -c -
    cp "$work/gson.jar" "$gson"
fi
echo "4241c14a7727c34feea6507ec801318a3d4a90f070e4525681079fb94ee4c593  $gson" | sha256sum -c -
