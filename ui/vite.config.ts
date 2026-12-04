import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";

export default defineConfig({
  base: "/ui/",
  build: {outDir: "dist-android", emptyOutDir: true},
  plugins: [react(), tailwindcss()],
  server: { port: 5273 },
});
