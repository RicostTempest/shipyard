import { expect, test } from "vitest";
import { addNacosParameters } from "./project-parameters";

test("Nacos template has no environment credentials and marks PWD secret", () => {
  const values = addNacosParameters([], "omni-knowledge");
  expect(values.find((p) => p.name === "NACOS_AUTH_PWD")).toMatchObject({
    secret: true,
    defaultValue: "",
  });
  expect(values.find((p) => p.name === "NACOS_SERVER_ADDR")).toMatchObject({
    required: true,
    defaultValue: "",
  });
  expect(values.find((p) => p.name === "NACOS_DATA_ID")?.defaultValue).toBe(
    "omni-knowledge",
  );
});

test("Nacos template preserves existing values and is idempotent", () => {
  const saved = {
    name: "NACOS_DATA_ID",
    label: "custom",
    defaultValue: "cloud.yml",
    value: null,
    secret: false,
    required: true,
  };
  const once = addNacosParameters([saved], "omni-knowledge");
  expect(once[0]).toBe(saved);
  expect(addNacosParameters(once, "different-code")).toEqual(once);
  expect(new Set(once.map((p) => p.name)).size).toBe(once.length);
});
