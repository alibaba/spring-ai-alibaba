import { Ajv, type ValidateFunction } from "ajv";
import { Ajv2020 } from "ajv/dist/2020.js";
import { canonical, check, type Data } from "@agentrt/protocol";

// Definitions are frozen when the session is created. Do not coerce or mutate
// a model decision during validation because approval refers to these exact args.
const validators = new Map<string, ValidateFunction>();
export function argumentsFor(schema: Data) {
  const key = canonical(schema);
  const cached = validators.get(key);
  if (cached) return cached;
  check(key.length < 131072, "tool schema too large");
  const Validator = String(schema.$schema ?? "").includes("2020-12")
    ? Ajv2020
    : Ajv;
  const instance = new Validator({
    strict: false,
    validateFormats: false,
    ownProperties: true,
    allErrors: false,
  });
  let validate: ValidateFunction;
  try {
    validate = instance.compile(schema);
  } catch {
    check(false, "invalid tool schema");
  }
  check(!("$async" in validate), "asynchronous schemas unsupported");
  if (validators.size >= 256)
    validators.delete(validators.keys().next().value!);
  validators.set(key, validate);
  return validate;
}
