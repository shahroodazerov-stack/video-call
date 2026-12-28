"""Header-only emulator metadata, with no packet socket or network required."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


class FlowTest(unittest.TestCase):
    @unittest.skipUnless(sys.platform.startswith("linux"), "Linux NFQUEUE adapter")
    def test_local_ordinals(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "flow"
            subprocess.run(["cc", "-Wall", "-Werror", "-I", str(Path(__file__).parent),
                            "-x", "c", "-", "-o", str(path)], input=r"""
#define main queue_main
#include "queue.c"
#undef main
#include <assert.h>
int main(void) {
    unsigned char tcp[20] = {0, 7, 0, 8};
    unsigned flow=0, kind=0, span=0;
    tcp[12]=80;
    classify_tcp(tcp, 50, 320, &flow, &kind, &span);
    assert(flow==1 && kind==5 && span==1);
    classify_tcp(tcp, 50, 320, &flow, &kind, &span);
    assert(span==1);
    tcp[3]=7;
    classify_tcp(tcp, 50, 321, &flow, &kind, &span);
    assert(flow==1 && span==2);
    classify_tcp(tcp, 51, 321, &flow, &kind, &span);
    assert(span==3);
    tcp[3]=9;
    span=0;
    classify_tcp(tcp, 20, 321, &flow, &kind, &span);
    assert(flow==2 && kind==4 && span==0);
    tcp[13]=2;
    classify_tcp(tcp, 20, 321, &flow, &kind, &span);
    assert(kind==1 && span==0);
    tcp[12]=240;
    kind=0;
    classify_tcp(tcp, 20, 321, &flow, &kind, &span);
    assert(kind==0);
}
""", text=True, check=True)
            subprocess.run([path], check=True)
