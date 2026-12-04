#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

rand() { openssl rand -hex 16; }
cat > .env <<ENV
POSTGRES_PASSWORD=$(rand)
DB_OWNER_PASSWORD=$(rand)
DB_APP_PASSWORD=$(rand)
DB_REPORT_PASSWORD=$(rand)
APP_SECURITY_JWT_SECRET=$(openssl rand -base64 48 | tr -d '\n')
APP_SECURITY_ENCRYPTION_KEY=$(openssl rand -base64 32 | tr -d '\n')
APP_SECURITY_OTP_PEPPER=$(rand)
SPRING_PROFILES_ACTIVE=dev
ENV
echo ".env generated"
