import os, subprocess, sys
binary = sys.argv[1]
def check(args, code, marker):
    p = subprocess.run([binary, *args], input=b'', capture_output=True, timeout=3)
    assert p.returncode == code and marker in p.stderr and not p.stdout, (args,p.returncode,p.stderr)
check([], 64, b'INVALID_OPERATION')
check(['open','/'], 64, b'INVALID_OPERATION')
check(['install','/'], 64, b'INVALID_OPERATION')
check(['exec'], 64, b'INVALID_OPERATION')
check(['rm'], 64, b'INVALID_OPERATION')
if os.geteuid() != 0:
    for op in ('install','open','status'):
        check([op], 77, b'ROOT_NOT_GRANTED')
print('Root helper: rejected unknown operations/arbitrary arguments; denied root never enters the driver.')
