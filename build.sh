#!/usr/bin/env bash
# Builds GitGraph's release APK, and with "install" puts it on the phone over adb.
#
#   ./build.sh                 clean build of the APK
#   ./build.sh install         the same, then installs and opens it on the phone
#   ./build.sh --test install  runs the analyzer and the tests first
#
# Options:
#   --test         flutter analyze and flutter test before building
#   --incremental  keeps the last build's files: much faster, nothing is deleted
#   -h, --help     this help
set -euo pipefail

cd "$(dirname "$0")"

PACKAGE="com.github.contributions.github_contributions_widget"
APK="build/app/outputs/flutter-apk/app-release.apk"

export PATH="$HOME/development/flutter/bin:$PATH"
# Gradle needs a JDK 17 or newer; one already set in the environment wins
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk}"

install=false
test=false
clean=true
for arg in "$@"; do
	case "$arg" in
		install) install=true ;;
		--test) test=true ;;
		--incremental) clean=false ;;
		-h | --help)
			sed -n '2,11p' "$0" | sed 's/^# \{0,1\}//'
			exit 0
			;;
		*)
			echo "Unknown argument: $arg (see --help)" >&2
			exit 2
			;;
	esac
done

fail() {
	echo "Error: $*" >&2
	exit 1
}

# Checked before anything slow runs
command -v flutter >/dev/null || fail "flutter isn't in $HOME/development/flutter/bin nor in PATH"
[ -x "$JAVA_HOME/bin/java" ] || fail "no JDK in $JAVA_HOME (set JAVA_HOME to a JDK 17 or newer)"
if $install; then
	command -v adb >/dev/null || fail "adb isn't installed"
	devices=$(adb devices | awk 'NR > 1 && $2 == "device"' | wc -l)
	[ "$devices" -eq 1 ] || fail "expected one phone connected over adb, found $devices (see adb devices)"
fi

# The build's output is kept here, and shown when something fails
log=$(mktemp -t gitgraph-build.XXXXXX)
trap 'rm -f "$log"' EXIT

run() {
	local what=$1
	shift
	echo "$what…"
	if ! "$@" >"$log" 2>&1; then
		tail -n 40 "$log" >&2
		fail "$what failed (last lines above)"
	fi
}

if $test; then
	# Infos, such as deprecations, don't fail the build; warnings and errors do
	run "Analyzing" flutter analyze --no-fatal-infos
	run "Testing" flutter test
fi

if $clean; then rm -rf build; fi
run "Building the APK" flutter build apk --release
[ -f "$APK" ] || fail "the build reported success but $APK is missing"
echo "Built $APK ($(du -h "$APK" | cut -f1))"

if $install; then
	run "Installing on the phone" adb install -r "$APK"
	# Opens the app, which also redraws the widgets with the new version
	adb shell monkey -p "$PACKAGE" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
	echo "Installed and opened on the phone"
	# The build's files aren't needed once the APK is on the phone
	if $clean; then rm -rf build; fi
fi
