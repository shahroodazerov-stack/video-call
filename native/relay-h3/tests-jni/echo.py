import asyncio
from aioquic.asyncio import serve,QuicConnectionProtocol
from aioquic.h3.connection import H3Connection,H3_ALPN
from aioquic.h3.events import HeadersReceived,DataReceived
from aioquic.quic.configuration import QuicConfiguration
from aioquic.quic.events import ProtocolNegotiated
class Server(QuicConnectionProtocol):
    h3=None
    def quic_event_received(self,event):
        if isinstance(event,ProtocolNegotiated):
            assert event.alpn_protocol=='h3'
            self.h3=H3Connection(self._quic)
        if self.h3:
            for x in self.h3.handle_event(event):
                if isinstance(x,HeadersReceived):
                    hdr=dict(x.headers)
                    assert hdr[b'authorization']==b'Bearer fixture' and hdr[b':method']==b'POST'
                    self.h3.send_headers(x.stream_id,[(b':status',b'200')])
                elif isinstance(x,DataReceived):
                    self.h3.send_data(x.stream_id,x.data,False)
                self.transmit()
async def main():
    cfg=QuicConfiguration(is_client=False,alpn_protocols=H3_ALPN)
    cfg.load_cert_chain('cert.pem','tmp.pem')
    server=await serve('127.0.0.1',14433,configuration=cfg,create_protocol=Server)
    try:
        client=await asyncio.create_subprocess_exec('java','QuinnBridge.java')
        try:
            status = await asyncio.wait_for(client.wait(), 15)
            if status:
                raise RuntimeError("JNI probe failed")
        finally:
            if client.returncode is None:
                client.kill()
                await client.wait()
    finally:server.close()
asyncio.run(main())
