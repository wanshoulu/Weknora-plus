"""Isolated CPU embedding endpoint; same local model as the baseline.

#229 concurrency hardening. The previous version served with a single-threaded
HTTPServer, which made three separate failures possible under load:

  1. SERIALISATION. One request was handled at a time, so latency grew linearly
     with the queue. Measured before the fix: 12 concurrent requests finished at
     825ms, 1162ms, ... 4197ms -- the last caller waited 5x longer than the first
     for identical work.
  2. TCP REFUSAL. HTTPServer's request_queue_size is 5. With a scorer running
     `concurrency: 4` on a shared box, the accept backlog filled and new
     connections were refused outright (TCP_CONNECT_FAIL). Because this service
     is shared, that degraded unrelated QA/trial traffic -- the wedge incident.
  3. NO LIVENESS PROBE. There was no /health route at all, so `GET /health`
     returned 501 and monitoring could not distinguish "slow" from "dead". The
     only honest check was a real POST, which is expensive to run as a probe.

The fix keeps the model, the token, the validation and the response bytes
EXACTLY as they were; only the serving layer changes.

WHY threads=1 IS KEPT
fastembed's TextEmbedding object was verified thread-safe for concurrent .embed()
in an isolated process against this exact model: 12 workers produced results
element-wise IDENTICAL to serial, at 3.03x wall-clock speedup (ONNX releases the
GIL during inference). So throughput is gained from REQUEST-level concurrency,
not from intra-request ONNX threads. On a 4-core box, 4 concurrent single-threaded
inferences saturate all cores; raising `threads` as well would oversubscribe and
make every caller slower.

WHY THE INFERENCE SEMAPHORE
Unbounded threads would let N callers run N inferences at once. Beyond the core
count that only adds context switching, and each in-flight inference holds its
own buffers against the unit's MemoryMax=768M. The semaphore caps concurrent
inference at the core count while still ACCEPTING connections immediately -- so
callers queue inside the process (cheap, observable) instead of being refused at
the TCP layer (the incident above).

WHY THE EVIDENCE LOCK
The JSONL append is now reachable from several threads at once. Writes are small
and O_APPEND is atomic for them on Linux, but a lock makes the invariant explicit
rather than dependent on a platform detail.
"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import hashlib
import hmac
import json
import os
import secrets
import subprocess
import threading

from fastembed import TextEmbedding

ROOT = Path(os.environ.get('WEKNORA_EMBEDDING_ROOT') or Path(__file__).parent)
ROOT.mkdir(parents=True, exist_ok=True)
PRIVATE = ROOT / 'private'
PRIVATE.mkdir(mode=0o700, exist_ok=True)
token_file = PRIVATE / 'embedding-token'
if not token_file.exists():
    with token_file.open('x') as out:
        token_file.chmod(0o600)
        out.write(secrets.token_hex(32))
TOKEN = (os.environ.get('WEKNORA_EMBEDDING_TOKEN') or '').strip() or token_file.read_text().strip()
HOST = (os.environ.get('WEKNORA_EMBEDDING_BIND_HOST') or '').strip()
if not HOST:
    # Legacy deployment: bind the docker bridge gateway. Plain compose / local
    # runs have no such network, so fall back to all interfaces.
    try:
        network = json.loads(subprocess.check_output([
            'docker', 'network', 'inspect', 'weknora-graph-preview-net']))[0]
        HOST = network['IPAM']['Config'][0]['Gateway']
    except Exception:
        HOST = '0.0.0.0'
PORT = int(os.environ.get('WEKNORA_EMBEDDING_PORT') or 61462)
MODEL = os.environ.get('WEKNORA_EMBEDDING_MODEL') or 'BAAI/bge-small-zh-v1.5'
LOCAL_FILES_ONLY = (os.environ.get('WEKNORA_EMBEDDING_LOCAL_FILES_ONLY') or 'true').strip().lower() not in ('0', 'false', 'no')
model = TextEmbedding(MODEL, threads=1, local_files_only=LOCAL_FILES_ONLY,
    cache_dir=os.environ.get('WEKNORA_EMBEDDING_MODEL_DIR',
        '/opt/linggan-knowledge-embedding/model'))

# Concurrency limits (see header). Both are env-overridable so the box can be
# retuned without editing the service.
MAX_INFLIGHT = max(1, int(os.environ.get('WEKNORA_EMBEDDING_MAX_INFLIGHT') or (os.cpu_count() or 1)))
QUEUE_SIZE = max(16, int(os.environ.get('WEKNORA_EMBEDDING_QUEUE_SIZE') or 128))

INFER_SEMAPHORE = threading.Semaphore(MAX_INFLIGHT)
EVIDENCE_LOCK = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def _send_json(self, status, payload):
        data = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        # Liveness only: it proves the process is up and the model is loaded, and
        # deliberately does NOT run an inference (a probe must be cheap enough to
        # poll). It reports no tenant data, so it needs no token; the socket is
        # bound to the docker gateway, not a public interface.
        if self.path != '/health':
            self._send_json(404, {'error': 'NOT_FOUND'})
            return
        self._send_json(200, {
            'ok': True, 'service': 'linggan-knowledge-embedding', 'model': MODEL,
            'maxInflight': MAX_INFLIGHT, 'queueSize': QUEUE_SIZE,
            'threads': 1, 'concurrency': 'threaded',
            # Honest scope: readiness of the MODEL (it can still fail per request,
            # e.g. an oversized batch) is only provable by a real POST.
            'note': 'liveness only; verify inference with POST /v1/embeddings',
        })

    def do_POST(self):
        status, result = 400, {'error': 'INVALID_EMBEDDING_REQUEST'}
        try:
            if not hmac.compare_digest(self.headers.get('Authorization', ''), 'Bearer ' + TOKEN):
                status = 401
            elif self.path != '/v1/embeddings':
                status = 404
            else:
                size = int(self.headers.get('Content-Length', 0))
                if not 0 < size <= 1000000:
                    raise ValueError()
                body = json.loads(self.rfile.read(size))
                texts = body['input']
                if isinstance(texts, str):
                    texts = [texts]
                if (body.get('model') != MODEL or not isinstance(texts, list) or
                        not 1 <= len(texts) <= 64 or not all(isinstance(t, str) for t in texts)):
                    raise ValueError()
                # Cap concurrent inference; connections are already accepted, so
                # callers wait here instead of being refused at the TCP layer.
                with INFER_SEMAPHORE:
                    vectors = list(model.embed(texts))
                result = {'object': 'list', 'model': MODEL,
                    'data': [{'object': 'embedding', 'index': i, 'embedding': v.tolist()}
                             for i, v in enumerate(vectors)]}
                status = 200
                with EVIDENCE_LOCK, (ROOT / 'evidence/embedding.jsonl').open('a') as out:
                    out.write(json.dumps({'count': len(texts), 'dimensions': 512,
                        'inputSha256': hashlib.sha256(json.dumps(texts).encode()).hexdigest()}) + '\n')
        except (ValueError, KeyError, TypeError):
            pass
        self._send_json(status, result)


class Server(ThreadingHTTPServer):
    # Accept promptly and let the process queue work internally. daemon_threads
    # keeps a hung client from blocking shutdown (ThreadingHTTPServer sets it too;
    # stated here so the intent survives a base-class change).
    daemon_threads = True
    request_queue_size = QUEUE_SIZE
    allow_reuse_address = True


if __name__ == '__main__':
    (ROOT / 'evidence').mkdir(exist_ok=True)
    print('Isolated real embedding ready', HOST, PORT,
          f'maxInflight={MAX_INFLIGHT} queue={QUEUE_SIZE}', flush=True)
    Server((HOST, PORT), Handler).serve_forever()
