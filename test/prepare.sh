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
