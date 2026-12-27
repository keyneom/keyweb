import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { App } from "./App";
import "./ui/tokens.css";
import "./ui/kit.css";

const root = document.getElementById("root");
if (!root) throw new Error("Keyweb could not find its root element.");

if (window.top !== window.self) {
  // Another site showing Keyweb inside itself can lay its own buttons over
  // these, and have somebody press "Share" believing it says something else.
  // GitHub Pages can't send the header that forbids it, so it is refused here.
  root.textContent = "Keyweb doesn't open inside another page. Go to it directly instead.";
} else {
  createRoot(root).render(
    <StrictMode>
      <App />
    </StrictMode>,
  );
}
