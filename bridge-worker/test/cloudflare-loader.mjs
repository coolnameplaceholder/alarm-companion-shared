const STUB = `
export class WorkerEntrypoint {
  constructor(ctx, env) { this.ctx = ctx; this.env = env; }
}
export class DurableObject {}
export class RpcTarget {}
export class WorkflowEntrypoint {}
export const env = {};
export const exports = {};
`;

export async function resolve(specifier, context, nextResolve) {
  if (specifier === "cloudflare:workers") {
    return {
      url: `data:text/javascript,${encodeURIComponent(STUB)}`,
      shortCircuit: true,
    };
  }
  return nextResolve(specifier, context);
}

