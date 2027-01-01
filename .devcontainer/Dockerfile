FROM mcr.microsoft.com/devcontainers/java:1-21-bookworm

# Remove stale Yarn apt source whose missing signing key breaks apt-get update during feature installs.
RUN grep -rl 'dl.yarnpkg.com' /etc/apt/sources.list.d/ 2>/dev/null | xargs -r rm -f
