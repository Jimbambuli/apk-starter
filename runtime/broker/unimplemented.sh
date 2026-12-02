#!/bin/bash
# unimplemented.sh KNOWN OUT DIR...: the UNIMPLEMENTED methods (broker and app-local stand-ins log each once per process) in
# all logs under the DIRs, counted, into OUT; exit 1 if one is not in KNOWN (data/unimplemented-known.txt)
K=$1; O=$2; shift 2
find "$@" -xdev -type f -name '*.log' -exec grep -aho 'UNIMPLEMENTED [A-Za-z.$_0-9/]*' {} + | sort | uniq -c | sort -rn > $O
new=$(awk '{print $3}' $O | grep -vxF -f <(grep -vE '^(#|\[| |$)' $K))
echo "asked for, not implemented: $(wc -l < $O) methods ($O)"
[ -z "$new" ] && exit 0
echo "not in $(basename $K):"; echo "$new" | sed 's/^/  /'; exit 1
