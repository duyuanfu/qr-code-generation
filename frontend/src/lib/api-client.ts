/**
 * 浏览器侧请求封装。
 *
 * 前端通过 next.config.mjs 的 rewrites 把 /api/** 代理到 Java 后端，
 * 这里只负责统一挂上 Authorization 头并拆解后端的 Result 结构：
 *   { success, code, message, data }
 *
 * 大文件上传走分片（见 `uploadInChunks`）：本站后端允许 500MB，
 * 但请求要先过 Cloudflare，而 CF 按套餐把单请求体卡在 100MB / 200MB，
 * 超了就在边缘返回 413、请求根本到不了后端。切片之后每片只有 4MB，
 * 整条链路上就不再有「文件太大」这回事。
 */

export class ApiError extends Error {
  code?: number;

  constructor(message: string, code?: number) {
    super(message);
    this.name = 'ApiError';
    this.code = code;
  }
}

/** 需要登录态的普通 fetch 可用它取到带 Bearer 的请求头 */
export function authHeaders(extra: Record<string, string> = {}): Record<string, string> {
  const headers: Record<string, string> = { ...extra };
  if (typeof window !== 'undefined') {
    const token = localStorage.getItem('token');
    if (token) headers['Authorization'] = `Bearer ${token}`;
  }
  return headers;
}

export async function apiFetch<T = unknown>(input: string, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers || {});

  if (typeof window !== 'undefined') {
    const token = localStorage.getItem('token');
    if (token) headers.set('Authorization', `Bearer ${token}`);
  }

  if (init.body && !(init.body instanceof FormData) && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json');
  }

  const res = await fetch(input, { ...init, headers, cache: 'no-store' });

  let json: any = null;
  try {
    json = await res.json();
  } catch {
    throw new ApiError(`服务响应异常 (HTTP ${res.status})`, res.status);
  }

  if (!json || json.success !== true) {
    throw new ApiError(json?.message || `请求失败 (HTTP ${res.status})`, json?.code ?? res.status);
  }

  return json.data as T;
}

// ============================================================ 文件上传

/** 上传成功后的文件记录，字段与后端 `POST /api/upload` 返回一致 */
export interface UploadedFile {
  id: string;
  name: string;
  url: string;
  size: number;
  type: string;
}

export interface UploadOptions {
  /** 整体进度回调：ratio ∈ [0,1]，uploadedBytes 为已发送字节数 */
  onProgress?: (ratio: number, uploadedBytes: number) => void;
  signal?: AbortSignal;
}

/**
 * 与后端 ChunkedUploadService.CHUNK_SIZE 必须一致。
 *
 * 4MB 而不是 8MB：慢速上行（家宽 / 4G）下 8MB 一片会让 Cloudflare 等源站
 * 超过 100 秒而返回 524，前几片随机失败。减半后每片耗时明显低于超时线。
 */
export const CHUNK_SIZE = 4 * 1024 * 1024;

/** 不超过一片的文件没必要走「开会话 → 传片 → 合并」三段式，直接一次性 POST */
const CHUNK_THRESHOLD = CHUNK_SIZE;

/**
 * 并发片数。
 *
 * 从 3 降到 2：慢速上行时 3 路会把带宽切成三份，每片都变慢，
 * 反而更容易撞上 CF 的 100 秒上限（524）。2 路让每片更快结束，
 * 总耗时基本不变，稳定性明显更好。
 */
const CHUNK_CONCURRENCY = 2;

/** 单片最多尝试次数（含首次）。分片的意义就是「失败的只有 4MB」，重传必须便宜 */
const CHUNK_ATTEMPTS = 3;

/** 后端 / 前置代理返回的都是 `{success,error}` 或 HTML 错页，统一抽成一句话 */
async function readError(res: Response): Promise<string> {
  const text = await res.text().catch(() => '');
  if (!text) return `HTTP ${res.status}`;
  try {
    const json = JSON.parse(text);
    return json?.error || json?.message || `HTTP ${res.status}`;
  } catch {
    // 代理层的 413 是整页 HTML，别把标签甩给用户
    return text.trim().startsWith('<') ? `HTTP ${res.status}` : text.slice(0, 200);
  }
}

/** 带 401 / 413 / 429 分段解释的错误映射，一次性与分片两条路径共用 */
function toUploadError(status: number, message: string, file: File): ApiError {
  if (status === 401) return new ApiError('上传前请先登录账号。', 401);
  if (status === 429) return new ApiError(message || '上传过于频繁，请稍等一分钟再试。', 429);
  if (status === 413) {
    return new ApiError(
      `${message && message !== 'HTTP 413' ? message : '请求在到达服务器之前就被前置代理拦下了'} ` +
        `当前文件 ${(file.size / 1024 / 1024).toFixed(1)}MB。`,
      413
    );
  }
  return new ApiError(message || `上传失败（HTTP ${status}）`, status);
}

/** 一次性上传：整文件一个 multipart POST */
async function uploadWhole(file: File, opts: UploadOptions): Promise<UploadedFile> {
  const formData = new FormData();
  formData.append('files', file);

  const res = await fetch('/api/upload', {
    method: 'POST',
    headers: authHeaders(),
    body: formData,
    signal: opts.signal,
  });

  const data = await res.json().catch(() => null);
  if (!res.ok || !data?.success || !data?.files?.length) {
    throw toUploadError(res.status, data?.error || data?.message || '', file);
  }
  opts.onProgress?.(1, file.size);
  return data.files[0] as UploadedFile;
}

/** 无进度事件可用的分片上传请求；进度靠 XHR 的 upload.onprogress */
function putChunk(
  uploadId: string,
  index: number,
  blob: Blob,
  onLoaded: (bytes: number) => void,
  signal?: AbortSignal
): Promise<void> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open(
      'PUT',
      `/api/upload/chunk?uploadId=${encodeURIComponent(uploadId)}&index=${index}`
    );

    const headers = authHeaders();
    Object.entries(headers).forEach(([k, v]) => xhr.setRequestHeader(k, v));
    // 裸字节，不走 multipart：服务端可以直接把请求体当分片写入，省一层 boundary 解析
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');

    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) onLoaded(e.loaded);
    };
    xhr.onload = () => {
      if (xhr.status >= 200 && xhr.status < 300) {
        onLoaded(blob.size);
        resolve();
        return;
      }
      let message = `HTTP ${xhr.status}`;
      try {
        const json = JSON.parse(xhr.responseText);
        message = json?.error || json?.message || message;
      } catch {
        // 非 JSON（代理错页）就用状态码
      }
      reject(new ApiError(message, xhr.status));
    };
    xhr.onerror = () => reject(new ApiError('网络中断', 0));
    xhr.onabort = () => reject(new DOMException('上传已取消', 'AbortError'));

    if (signal) {
      if (signal.aborted) {
        xhr.abort();
        return;
      }
      signal.addEventListener('abort', () => xhr.abort(), { once: true });
    }

    xhr.send(blob);
  });
}

/** 单片带重试：网络抖动 / 5xx 重发，4xx（参数错、会话没了）直接抛给上层 */
async function putChunkWithRetry(
  uploadId: string,
  index: number,
  blob: Blob,
  onLoaded: (bytes: number) => void,
  signal?: AbortSignal
): Promise<void> {
  let lastError: unknown;
  for (let attempt = 1; attempt <= CHUNK_ATTEMPTS; attempt++) {
    if (signal?.aborted) throw new DOMException('上传已取消', 'AbortError');
    try {
      await putChunk(uploadId, index, blob, onLoaded, signal);
      return;
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') throw err;
      const status = err instanceof ApiError ? err.code ?? 0 : 0;
      const retriable = status === 0 || status === 408 || status === 429 || status >= 500;
      lastError = err;
      if (!retriable || attempt === CHUNK_ATTEMPTS) break;
      await new Promise((r) => setTimeout(r, 400 * attempt));
    }
  }
  throw lastError;
}

/**
 * 固定并发数的任务池；任一分片彻底失败就整体中断。
 *
 * <p>中断是「真的停」：`failed` 立起来后其它 worker 不再取新片。
 * 只用 Promise.all 的 reject 是不够的 —— 它只会让调用方先拿到错误，
 * 剩下的 worker 照样把整个文件传完，用户的流量白烧。
 */
async function runPool(total: number, limit: number, task: (index: number) => Promise<void>): Promise<void> {
  let cursor = 0;
  let failed: unknown = null;
  const workers = Array.from({ length: Math.min(limit, total) }, async () => {
    while (cursor < total && failed === null) {
      const index = cursor++;
      try {
        await task(index);
      } catch (err) {
        failed = err;
        throw err;
      }
    }
  });
  await Promise.all(workers);
}

async function postJson(url: string, body: unknown, signal?: AbortSignal) {
  const res = await fetch(url, {
    method: 'POST',
    headers: authHeaders({ 'Content-Type': 'application/json' }),
    body: JSON.stringify(body),
    signal,
  });
  const json = await res.json().catch(() => null);
  if (!res.ok || !json?.success) {
    throw new ApiError(json?.error || json?.message || `HTTP ${res.status}`, res.status);
  }
  return json as Record<string, any>;
}

/**
 * 合并请求单独加一层重试。
 *
 * 服务端把 uploadId → 成品缓存住了，重复 complete 会返回同一个结果，
 * 所以重试完全安全；而这一步失败意味着用户要重传整个文件 —— 整条链路上最贵的一次失败。
 */
async function completeWithRetry(uploadId: string, signal?: AbortSignal) {
  let lastError: unknown;
  for (let attempt = 1; attempt <= CHUNK_ATTEMPTS; attempt++) {
    try {
      return await postJson('/api/upload/chunk/complete', { uploadId }, signal);
    } catch (err) {
      lastError = err;
      const status = err instanceof ApiError ? err.code ?? 0 : 0;
      const retriable = status === 0 || status === 408 || status === 429 || status >= 500;
      if (!retriable || attempt === CHUNK_ATTEMPTS) break;
      await new Promise((r) => setTimeout(r, 500 * attempt));
    }
  }
  throw lastError;
}

/** 分片上传：init → 并发传片 → complete */
async function uploadInChunks(file: File, opts: UploadOptions): Promise<UploadedFile> {
  const init = await postJson(
    '/api/upload/chunk/init',
    { fileName: file.name, fileSize: file.size, contentType: file.type || 'application/octet-stream' },
    opts.signal
  );

  const uploadId = init.uploadId as string;
  const chunkSize = init.chunkSize as number;
  const totalChunks = init.totalChunks as number;
  const loaded = new Array<number>(totalChunks).fill(0);

  const report = () => {
    const sent = loaded.reduce((a, b) => a + b, 0);
    opts.onProgress?.(Math.min(1, sent / file.size), sent);
  };
  report();

  try {
    await runPool(totalChunks, CHUNK_CONCURRENCY, async (index) => {
      const start = index * chunkSize;
      const blob = file.slice(start, Math.min(start + chunkSize, file.size));
      await putChunkWithRetry(
        uploadId,
        index,
        blob,
        (bytes) => {
          loaded[index] = Math.min(bytes, blob.size);
          report();
        },
        opts.signal
      );
    });

    const done = await completeWithRetry(uploadId, opts.signal);
    if (!done.files?.length) throw new ApiError('合并失败：服务端没有返回文件信息', 500);
    opts.onProgress?.(1, file.size);
    return done.files[0] as UploadedFile;
  } catch (err) {
    // 失败就把半截分片清掉，别让用户的磁盘配额挂在服务端
    fetch(`/api/upload/chunk?uploadId=${encodeURIComponent(uploadId)}`, {
      method: 'DELETE',
      headers: authHeaders(),
    }).catch(() => undefined);
    throw err;
  }
}

/**
 * 上传单个文件，自动选择路径：≤ 4MB 一次性传，更大的切 4MB 分片。
 * 分片路径让请求体永远远低于 Cloudflare / Nginx 的上限，500MB 也能传完。
 */
export async function uploadFile(file: File, opts: UploadOptions = {}): Promise<UploadedFile> {
  if (file.size <= CHUNK_THRESHOLD) {
    return uploadWhole(file, opts);
  }
  return uploadInChunks(file, opts);
}

/** 多文件上传：逐个串行，进度按「已完成字节 + 当前文件进度」折算成整体比例 */
export async function uploadFiles(files: File[], opts: UploadOptions = {}): Promise<UploadedFile[]> {
  const totalBytes = files.reduce((sum, f) => sum + f.size, 0);
  let completed = 0;
  const results: UploadedFile[] = [];

  for (const file of files) {
    const uploaded = await uploadFile(file, {
      signal: opts.signal,
      onProgress: (_, sent) => {
        if (totalBytes > 0) opts.onProgress?.((completed + sent) / totalBytes, completed + sent);
      },
    });
    completed += file.size;
    results.push(uploaded);
  }
  return results;
}

/** 上传单个文件，返回后端去重后的访问地址（GIF 素材 / 收款码等小文件场景） */
export async function uploadSingleFile(file: File): Promise<string> {
  const uploaded = await uploadFile(file);
  return uploaded.url;
}
