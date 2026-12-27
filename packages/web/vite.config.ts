import react from "@vitejs/plugin-react";
import { defineConfig, type Plugin } from "vite";

// The dev port is assigned by the harness via PORT when it needs to avoid a
// collision; nothing in Keyweb depends on a fixed port yet.
const env = (globalThis as { process?: { env?: Record<string, string | undefined> } }).process?.env;
const port = Number(env?.["PORT"]) || undefined;

/**
 * What the page may load, run and talk to.
 *
 * This page holds every password somebody has, open, in memory. Without this,
 * one bad dependency or one missed bit of escaping could send them anywhere.
 * With it, script comes from this site and Google's sign-in and file chooser,
 * and the only thing the page can talk to is Google.
 *
 * In a tag because GitHub Pages can't send headers. Only in what is built: the
 * dev server puts its own script in the page to reload it.
 */
const POLICY = [
  "default-src 'none'",
  // The second is what lets Argon2 run, for KeePass files. It doesn't allow eval.
  "script-src 'self' 'wasm-unsafe-eval' https://accounts.google.com/gsi/client https://apis.google.com",
  "style-src 'self' 'unsafe-inline' https://accounts.google.com/gsi/style",
  "img-src 'self' blob: data: https://*.gstatic.com https://*.googleusercontent.com",
  "font-src 'self'",
  "media-src 'self' blob:",
  "connect-src 'self' https://www.googleapis.com https://accounts.google.com/gsi/",
  "frame-src https://accounts.google.com https://docs.google.com https://content.googleapis.com",
  "manifest-src 'self'",
  "base-uri 'none'",
  "form-action 'none'",
].join("; ");

const contentPolicy: Plugin = {
  name: "keyweb-content-policy",
  apply: "build",
  // After the charset, which has to come within the first kilobyte, and ahead
  // of everything it is meant to govern.
  transformIndexHtml: (html) =>
    html.replace(
      /<meta charset="[^"]*" \/>/,
      (charset) =>
        `${charset}\n    <meta http-equiv="Content-Security-Policy" content="${POLICY}" />`,
    ),
};

export default defineConfig({
  plugins: [react(), contentPolicy],
  base: "./",
  ...(port ? { server: { port } } : {}),
});
