#!/usr/bin/env node
// Logic mirror for pickCombo in ClaudeExtensionInstaller.kt.
//
// Mirrors the Kotlin exactly: combosArray parses the /api/combos body as an
// array or an object holding one under `combos` or `data`; pickCombo returns
// the combo marked default (`default`, `isDefault` or `is_default`), else
// the first combo with a valid name. Members are never checked: any AI model
// inside the combo serves the request, the combo is the endpoint for the
// Opus 5.5 model label. Null when the body holds no usable combo.
//
// Run: node scripts/test-combo-pick.mjs ; exit 0 only when all cases pass.

const COMBO_NAME = /^[A-Za-z0-9_-]+$/;

function combosArray(body) {
    let parsed;
    try {
        parsed = JSON.parse(body);
    } catch {
        return null;
    }
    if (Array.isArray(parsed)) return parsed;
    if (parsed && typeof parsed === "object") {
        if (Array.isArray(parsed.combos)) return parsed.combos;
        if (Array.isArray(parsed.data)) return parsed.data;
    }
    return null;
}

function optBoolean(obj, key) {
    const v = obj[key];
    if (v === true) return true;
    if (typeof v === "string" && v.toLowerCase() === "true") return true;
    return false;
}

function pickCombo(body) {
    const array = combosArray(body);
    if (array === null) return null;
    let first = null;
    for (const entry of array) {
        if (!entry || typeof entry !== "object" || Array.isArray(entry)) continue;
        const name = typeof entry.name === "string" ? entry.name : "";
        if (!COMBO_NAME.test(name)) continue;
        if (first === null) first = name;
        if (optBoolean(entry, "default") || optBoolean(entry, "isDefault") || optBoolean(entry, "is_default")) {
            return name;
        }
    }
    return first;
}

const cases = [
    // [label, body, expected]
    ["single combo, members include opus-5-5", JSON.stringify([{ name: "opus-combo", models: ["claude-opus-5-5"] }]), "opus-combo"],
    ["single combo, members Sonnet only is used", JSON.stringify([{ name: "sonnet-combo", models: ["claude-sonnet-4-5"] }]), "sonnet-combo"],
    ["single combo, members GPT", JSON.stringify([{ name: "gpt-combo", models: ["gpt-5"] }]), "gpt-combo"],
    ["single combo, members Gemini", JSON.stringify([{ name: "gemini-combo", models: ["gemini-3-pro"] }]), "gemini-combo"],
    ["single combo, no models field at all", JSON.stringify([{ name: "plain-combo" }]), "plain-combo"],
    ["single combo, empty models array", JSON.stringify([{ name: "empty-models", models: [] }]), "empty-models"],
    ["zero combos, empty array", "[]", null],
    ["zero combos, object with empty combos", JSON.stringify({ combos: [] }), null],
    ["zero combos, object with empty data", JSON.stringify({ data: [] }), null],
    ["multiple, first marked default", JSON.stringify([{ name: "first", default: true }, { name: "second" }]), "first"],
    ["multiple, second marked default", JSON.stringify([{ name: "first" }, { name: "second", default: true }]), "second"],
    ["multiple, third marked default", JSON.stringify([{ name: "a" }, { name: "b" }, { name: "c", default: true }]), "c"],
    ["multiple, none marked default, first wins", JSON.stringify([{ name: "first" }, { name: "second" }, { name: "third" }]), "first"],
    ["multiple, second marked isDefault", JSON.stringify([{ name: "first" }, { name: "second", isDefault: true }]), "second"],
    ["multiple, second marked is_default", JSON.stringify([{ name: "first" }, { name: "second", is_default: true }]), "second"],
    ["first default false, second default true", JSON.stringify([{ name: "first", default: false }, { name: "second", default: true }]), "second"],
    ["object wrapper combos, single non-Opus combo", JSON.stringify({ combos: [{ name: "wrapped", models: ["deepseek-chat"] }] }), "wrapped"],
    ["object wrapper data, single non-Opus combo", JSON.stringify({ data: [{ name: "wrapped-data", models: ["qwen-3"] }] }), "wrapped-data"],
    ["invalid name with space first, valid second", JSON.stringify([{ name: "bad name" }, { name: "good-one" }]), "good-one"],
    ["only an empty name", JSON.stringify([{ name: "" }]), null],
    ["only a name with special chars", JSON.stringify([{ name: "bad name!" }]), null],
    ["non-object entry first, valid second", JSON.stringify(["just-a-string", { name: "good-one" }]), "good-one"],
    ["combo with no name field, valid second", JSON.stringify([{ models: ["gpt-5"] }, { name: "good-one" }]), "good-one"],
    ["name with underscore, hyphen and digits", JSON.stringify([{ name: "my_combo-2", models: ["llama-4"] }]), "my_combo-2"],
    ["invalid JSON", "{not json", null],
    ["JSON string, not array or object", '"just a string"', null],
    ["object with neither combos nor data", JSON.stringify({ other: [] }), null],
    ["default-marked combo has invalid name, valid one after", JSON.stringify([{ name: "bad name", default: true }, { name: "good-one" }]), "good-one"],
    ["default-marked combo after two valid combos", JSON.stringify([{ name: "first" }, { name: "second" }, { name: "third", default: true }]), "third"],
];

let failed = 0;
for (const [label, body, expected] of cases) {
    const got = pickCombo(body);
    if (got === expected) {
        console.log(`PASS: ${label}`);
    } else {
        failed += 1;
        console.log(`FAIL: ${label} (expected ${JSON.stringify(expected)}, got ${JSON.stringify(got)})`);
    }
}
console.log(`${cases.length - failed}/${cases.length} cases passed`);
if (failed > 0) process.exit(1);
