#!/bin/bash
set -euo pipefail

manager='com.jetbrains.jdi.VirtualMachineManagerImpl.testVirtualMachineManager'
in_place=(-i)
if [[ $OSTYPE == darwin* ]]; then
  in_place+=('')
fi

find test -type f -name '*.java' -exec sed "${in_place[@]}" \
  -e "s/Bootstrap\\.virtualMachineManager/$manager/g" \
  -e 's/Class\.forName("com\.sun\.tools\.jdi\.ObjectReferenceImpl/Class.forName("com.jetbrains.jdi.ObjectReferenceImpl/g' \
  -e 's/import com\.sun\.tools\.jdi\.ReferenceTypeImpl/import com.jetbrains.jdi.ReferenceTypeImpl/g' {} +

# jtreg resolves /jb-jdi.jar against the JBR checkout via external.lib.roots.
jdi_jar="$(dirname "$0")/jb-jdi.jar"
if [[ -f "$jdi_jar" && ! "$jdi_jar" -ef jb-jdi.jar ]]; then
  cp "$jdi_jar" jb-jdi.jar
fi

# The attach tests pass test.class.path to the child debugger.
attach_tests=test/hotspot/jtreg/vmTestbase/nsk/jdi/AttachingConnector
library='@library /vmTestbase /jb-jdi.jar'
for file in "$attach_tests"/{attach/attach004,attachnosuspend/attachnosuspend002}/TestDescription.java; do
  sed "${in_place[@]}" "s|@library /vmTestbase$|$library|" "$file"
  if ! grep -Fq "$library" "$file"; then
    echo "Missing jb-jdi library in $file" >&2
    exit 1
  fi
done

for file in test/jdk/com/sun/jdi/VMConnection.java \
            test/hotspot/jtreg/vmTestbase/nsk/share/jdi/{Binder,ConnectorTest}.java; do
  if ! grep -Fq "$manager()" "$file"; then
    echo "Missing jb-jdi manager call in $file" >&2
    exit 1
  fi
done

status=0
grep -rnE --include='*.java' 'Bootstrap[[:blank:]]*\.[[:blank:]]*virtualMachineManager[[:blank:]]*\(' test || status=$?
case $status in
  0) echo 'Found remaining calls to the stock JDI manager' >&2; exit 1 ;;
  1) ;; # No matches.
  *) exit "$status" ;;
esac
