// Deployed to Cloudflare Worker `github-proxy` (custom domain: openhoyi.ios.dog).
// Binding required: R2 bucket `OPENHOYI_R2` -> `openhoyi-dist`.
// Serves synced release assets directly from R2 (with Range/ETag/HEAD support)
// and falls back transparently to GitHub / GitHub Pages when an object is absent.

const R2_ALLOWED_METHODS = new Set(['GET', 'HEAD']);

function contentTypeForKey(key) {
  if (key.endsWith('.apk')) return 'application/vnd.android.package-archive';
  if (key.endsWith('.json')) return 'application/json; charset=utf-8';
  if (key.endsWith('.png')) return 'image/png';
  if (key.endsWith('.txt')) return 'text/plain; charset=utf-8';
  return 'application/octet-stream';
}

function cacheControlForKey(key) {
  if (key.endsWith('.apk')) return 'public, max-age=31536000, immutable';
  if (key.endsWith('/updates/dev.json')) return 'public, max-age=60, must-revalidate';
  return 'public, max-age=300';
}

function parseSingleByteRange(rangeHeader, size) {
  if (!rangeHeader) return null;
  const match = /^bytes=(\d*)-(\d*)$/i.exec(rangeHeader.trim());
  if (!match) return { invalid: true };
  const [, startStr, endStr] = match;
  if (startStr === '' && endStr === '') return { invalid: true };

  let start;
  let end;
  if (startStr === '') {
    const suffix = Number(endStr);
    if (!Number.isSafeInteger(suffix) || suffix <= 0) return { invalid: true };
    start = Math.max(0, size - suffix);
    end = size - 1;
  } else {
    start = Number(startStr);
    end = endStr === '' ? size - 1 : Number(endStr);
    if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end)) return { invalid: true };
    if (start < 0 || start >= size || end < start) return { invalid: true };
    end = Math.min(end, size - 1);
  }
  return { offset: start, length: end - start + 1, start, end };
}

async function tryServeFromR2(request, env, url) {
  if (!env || !env.OPENHOYI_R2 || !R2_ALLOWED_METHODS.has(request.method)) {
    return null;
  }
  const key = url.pathname.replace(/^\/+/, '');
  if (!key || key.includes('..')) return null;

  try {
    const isHead = request.method === 'HEAD';
    const rangeHeader = request.headers.get('Range');

    if (isHead) {
      const head = await env.OPENHOYI_R2.head(key);
      if (!head) return null;
      const headers = new Headers();
      head.writeHttpMetadata(headers);
      if (!headers.has('Content-Type')) headers.set('Content-Type', contentTypeForKey(key));
      if (!headers.has('Cache-Control')) headers.set('Cache-Control', cacheControlForKey(key));
      headers.set('ETag', head.httpEtag);
      if (head.uploaded) headers.set('Last-Modified', head.uploaded.toUTCString());
      headers.set('Accept-Ranges', 'bytes');
      headers.set('Content-Length', String(head.size));
      headers.set('Access-Control-Allow-Origin', '*');
      headers.set('X-OpenHOYI-Source', 'r2');
      return new Response(null, { status: 200, headers });
    }

    let parsedRange = null;
    if (rangeHeader) {
      const head = await env.OPENHOYI_R2.head(key);
      if (!head) return null;
      parsedRange = parseSingleByteRange(rangeHeader, head.size);
      if (parsedRange && parsedRange.invalid) {
        return new Response(null, {
          status: 416,
          headers: {
            'Content-Range': 'bytes */' + head.size,
            'Accept-Ranges': 'bytes',
            'Access-Control-Allow-Origin': '*',
            'X-OpenHOYI-Source': 'r2',
          },
        });
      }
    }

    const getOptions = parsedRange
      ? { range: { offset: parsedRange.offset, length: parsedRange.length } }
      : { onlyIf: request.headers };
    const object = await env.OPENHOYI_R2.get(key, getOptions);
    if (!object) return null;

    const headers = new Headers();
    object.writeHttpMetadata(headers);
    if (!headers.has('Content-Type')) headers.set('Content-Type', contentTypeForKey(key));
    if (!headers.has('Cache-Control')) headers.set('Cache-Control', cacheControlForKey(key));
    headers.set('ETag', object.httpEtag);
    if (object.uploaded) headers.set('Last-Modified', object.uploaded.toUTCString());
    headers.set('Accept-Ranges', 'bytes');
    headers.set('Access-Control-Allow-Origin', '*');
    headers.set('X-OpenHOYI-Source', 'r2');

    if (!('body' in object) || object.body === null) {
      return new Response(null, { status: 304, headers });
    }

    if (parsedRange) {
      headers.set('Content-Range', 'bytes ' + parsedRange.start + '-' + parsedRange.end + '/' + object.size);
      headers.set('Content-Length', String(parsedRange.length));
      return new Response(object.body, { status: 206, headers });
    }

    headers.set('Content-Length', String(object.size));
    return new Response(object.body, { status: 200, headers });
  } catch {
    return null;
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    const r2Response = await tryServeFromR2(request, env, url);
    if (r2Response) return r2Response;

    const pathParts = url.pathname.split('/').filter(Boolean);
    let targetHost = 'github.com';
    let targetPath = url.pathname;

    // If first segment is a github.io subdomain, use it as host
    if (pathParts.length > 0 && pathParts[0].endsWith('.github.io')) {
      targetHost = pathParts[0];
      targetPath = '/' + pathParts.slice(1).join('/');
    }

    const targetUrl = 'https://' + targetHost + targetPath + url.search;

    const response = await fetch(targetUrl, {
      method: request.method,
      headers: request.headers,
      body: ['GET', 'HEAD'].includes(request.method) ? undefined : request.body,
    });

    const newResponse = new Response(response.body, {
      status: response.status,
      statusText: response.statusText,
      headers: response.headers,
    });

    newResponse.headers.set('Access-Control-Allow-Origin', '*');
    newResponse.headers.set('X-OpenHOYI-Source', 'github-fallback');
    return newResponse;
  }
};
