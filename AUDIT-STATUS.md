# Dependency upgrades

Glide needs Vite 8 and React plugin 6 together. Updating either on its own broke installation. The frontend now uses Vite 8.4.4, plugin 6.3.1 and TypeScript 7.0.2 in package.json and package-lock.json. GitHub run 50495163351 passed the combined install, audit and build. The lockfile came from that run.

Check the final revision before merging. Keep optional changes separate.
