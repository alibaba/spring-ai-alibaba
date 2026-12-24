import { parse } from "acorn";
import { check, id, obj, type Data, type Json } from "@agentrt/runtime-sdk";
import type { Handler } from "./index.js";

type Expression = (bindings: Map<string, Json>) => Json;
type Instruction = { name: string; tool: string; args: Expression };
function key(raw: unknown) {
  const field = id(raw, "property");
  check(
    !["prototype", "constructor", "__proto__"].includes(field),
    "unsafe property",
  );
  return field;
}
// Compile only data constructors, constant keys, and references to earlier receipts.
// No eval, host globals, imports, arbitrary functions, prototypes, or loops.
function expression(e: Data, symbols: Set<string>, depth = 0): Expression {
  check(depth < 24 && e, "invalid expression");
  const child = (node: Data) => expression(node, symbols, depth + 1);
  switch (e.type) {
    case "Literal": {
      check(
        !e.regex &&
          !e.bigint &&
          (typeof e.value !== "number" || Number.isFinite(e.value)),
        "invalid literal",
      );
      return () => e.value;
    }
    case "Identifier": {
      check(symbols.has(e.name), "undefined variable");
      return (b) => b.get(e.name)!;
    }
    case "ObjectExpression": {
      const props = e.properties.map((p: Data) => {
        check(
          p.type === "Property" &&
            !p.computed &&
            !p.method &&
            p.kind === "init",
          "invalid property",
        );
        return [key(p.key.name ?? p.key.value), child(p.value)] as const;
      }) as [string, Expression][];
      return (b) => Object.fromEntries(props.map(([k, f]) => [k, f(b)]));
    }
    case "ArrayExpression": {
      const items: Expression[] = e.elements.map(child);
      return (b) => items.map((f) => f(b));
    }
    case "MemberExpression": {
      const parent = child(e.object);
      check(
        !e.computed && e.property.type === "Identifier",
        "static member required",
      );
      const k = key(e.property.name);
      return (b) => {
        const x = parent(b);
        check(
          x && typeof x === "object" && Object.hasOwn(x, k),
          "missing property",
        );
        return (x as Data)[k];
      };
    }
    default:
      throw Error("Unsupported expression in Code Mode");
  }
}
function compile(script: string, allowed: ReadonlySet<string>, limit: number) {
  check(
    typeof script === "string" && script.length <= 32768,
    "script size limit",
  );
  const nodes = parse(script, {
    ecmaVersion: 2022,
    allowAwaitOutsideFunction: true,
    allowReturnOutsideFunction: true,
  }).body;
  const last = nodes.pop();
  check(
    last?.type === "ReturnStatement" && last.argument && nodes.length <= limit,
    "missing return or too many operations",
  );
  const symbols = new Set<string>();
  const steps: Instruction[] = [];
  for (const node of nodes) {
    check(
      node.type === "VariableDeclaration" &&
        node.kind === "const" &&
        node.declarations.length === 1,
      "one constant per call",
    );
    const assignment = node.declarations[0];
    check(
      assignment.id.type === "Identifier" &&
        assignment.init?.type === "AwaitExpression",
      "await a tool call",
    );
    const call = assignment.init.argument;
    check(
      call.type === "CallExpression" &&
        call.arguments.length === 1 &&
        call.callee.type === "MemberExpression" &&
        !call.callee.computed &&
        call.callee.object.type === "Identifier" &&
        call.callee.object.name === "tools" &&
        call.callee.property.type === "Identifier",
      "registered tool required",
    );
    const tool = key(call.callee.property.name),
      name = key(assignment.id.name);
    check(name !== "tools" && allowed.has(tool), "tool denied");
    steps.push({ tool, name, args: expression(call.arguments[0], symbols) });
    symbols.add(name);
  }
  return { steps, result: expression(last.argument, symbols) };
}
/** Source is supplied by a trusted handler, e.g. from a completed model step. */
export function codeMode(
  source: (work: Parameters<Handler>[0]) => string,
  allow: string[],
  maxCalls = 16,
): Handler {
  check(
    Number.isInteger(maxCalls) && maxCalls >= 0 && maxCalls <= 64,
    "invalid code budget",
  );
  const permitted = new Set(allow);
  return async (work) => {
    check(
      work.phase === "ready" || work.phase === "apply",
      "invalid program phase",
    );
    const prior = work.checkpoint.program;
    const program: Data =
      prior?.turnId === work.turnId
        ? structuredClone(prior)
        : { turnId: work.turnId, source: source(work), results: [] };
    const available = new Set(
      work.definition.tools
        .filter((t) => permitted.has(t.name) && t.route !== "local")
        .map((t) => t.name),
    );
    const { steps, result } = compile(program.source, available, maxCalls);
    const i = program.results.length;
    check(i <= steps.length, "invalid program counter");
    const bindings = new Map<string, Json>(
      program.results.map((r: Data, n: number) => [steps[n].name, r.value]),
    );
    const checkpoint = { ...work.checkpoint, program };
    const callId = "code." + i;
    if (work.phase === "apply") {
      const outcome = work.outcomes[0];
      check(
        work.outcomes.length === 1 &&
          outcome.callId === callId &&
          outcome.name === steps[i]?.tool,
        "unexpected program receipt",
      );
      program.results.push({
        resultId: outcome.resultId,
        value: outcome.result,
      });
      if (outcome.failed) program.failed = true;
      return { kind: "apply", checkpoint, resultIds: [outcome.resultId] };
    }
    if (program.failed)
      return { kind: "fail", reason: "Code Mode operation failed" };
    const consumed = work.controls.map((x) => x.requestId);
    if (i === steps.length)
      return {
        kind: "complete",
        text: JSON.stringify(result(bindings)),
        checkpoint,
        consumed,
      };
    const step = steps[i];
    const args = obj(step.args(bindings));
    check(JSON.stringify(args).length <= 131072, "arguments too large");
    return {
      kind: "dispatch",
      calls: [{ name: step.tool, callId, args }],
      checkpoint,
      consumed,
    };
  };
}
