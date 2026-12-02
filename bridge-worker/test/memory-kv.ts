interface Entry {
  value: string;
  expiresAt?: number;
  metadata?: unknown;
}

export class MemoryKv {
  private readonly values = new Map<string, Entry>();

  private live(key: string): Entry | undefined {
    const entry = this.values.get(key);
    if (entry?.expiresAt !== undefined && entry.expiresAt <= Date.now()) {
      this.values.delete(key);
      return undefined;
    }
    return entry;
  }

  async get(key: string, typeOrOptions?: string | { type?: string }): Promise<unknown> {
    const entry = this.live(key);
    if (!entry) return null;
    const type = typeof typeOrOptions === "string" ? typeOrOptions : typeOrOptions?.type;
    if (type === "json") return JSON.parse(entry.value) as unknown;
    if (type === "arrayBuffer") return new TextEncoder().encode(entry.value).buffer;
    if (type === "stream") {
      return new ReadableStream({ start(controller) { controller.enqueue(new TextEncoder().encode(entry.value)); controller.close(); } });
    }
    return entry.value;
  }

  async getWithMetadata(key: string, typeOrOptions?: string | { type?: string }) {
    const entry = this.live(key);
    return {
      value: entry ? await this.get(key, typeOrOptions) : null,
      metadata: entry?.metadata ?? null,
      cacheStatus: null,
    };
  }

  async put(
    key: string,
    value: string | ArrayBuffer | ArrayBufferView | ReadableStream,
    options: { expiration?: number; expirationTtl?: number; metadata?: unknown } = {},
  ) {
    let stringValue: string;
    if (typeof value === "string") stringValue = value;
    else if (value instanceof ReadableStream) stringValue = await new Response(value).text();
    else {
      const bytes = value instanceof ArrayBuffer
        ? new Uint8Array(value)
        : new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
      stringValue = new TextDecoder().decode(bytes);
    }
    const expiresAt = options.expirationTtl
      ? Date.now() + options.expirationTtl * 1_000
      : options.expiration
        ? options.expiration * 1_000
        : undefined;
    this.values.set(key, { value: stringValue, expiresAt, metadata: options.metadata });
  }

  async delete(key: string) {
    this.values.delete(key);
  }

  async list(options: { prefix?: string; limit?: number; cursor?: string } = {}) {
    const prefix = options.prefix ?? "";
    const limit = options.limit ?? 1_000;
    const keys = [...this.values.keys()]
      .filter((key) => this.live(key) && key.startsWith(prefix))
      .sort()
      .slice(0, limit)
      .map((name) => ({ name, metadata: this.values.get(name)?.metadata,
        expiration: this.values.get(name)?.expiresAt === undefined ? undefined : this.values.get(name)!.expiresAt! / 1_000 }));
    return { keys, list_complete: true, cacheStatus: null };
  }

  has(key: string): boolean {
    return Boolean(this.live(key));
  }

  async mutateJson(prefix: string, mutate: (value: Record<string, unknown>) => void) {
    const key = [...this.values.keys()].find((candidate) => candidate.startsWith(prefix));
    if (!key) throw new Error(`No key with prefix ${prefix}`);
    const entry = this.values.get(key)!;
    const value = JSON.parse(entry.value) as Record<string, unknown>;
    mutate(value);
    entry.value = JSON.stringify(value);
  }
}

export function asKv(kv: MemoryKv): KVNamespace {
  return kv as unknown as KVNamespace;
}

