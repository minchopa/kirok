import { generateKeyPairSync } from "node:crypto";

/** A key for one run of the tests. */
export function testKey(): { privateKey: string; publicKey: string } {
  const pair = generateKeyPairSync("rsa", {
    modulusLength: 2048, privateKeyEncoding: { type: "pkcs8", format: "pem" }, publicKeyEncoding: { type: "spki", format: "der" },
  });
  return { privateKey: pair.privateKey, publicKey: pair.publicKey.toString("base64") };
}
