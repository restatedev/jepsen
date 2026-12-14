import { chmodSync, writeFileSync } from 'node:fs';

// Exchanges this workflow's GitHub OIDC token for a short-lived Google access token and writes
// it as a Docker env file (GOOGLE_BEARER_TOKEN=...), which Restate's GCS client reads. Google
// trusts only the Jepsen main workflow (gcp/main.tf), and the token reaches only the test bucket.
// It lasts one hour and cannot be refreshed, so mint one right before each GCS test.

const [output] = process.argv.slice(2);
const provider = process.env.GCP_WORKLOAD_IDENTITY_PROVIDER;
if (!output) throw new Error('Usage: gcs-token.mts <env-file>');
if (!provider || !/^projects\/[0-9]+\/locations\/global\/workloadIdentityPools\/[a-z0-9-]+\/providers\/[a-z0-9-]+$/.test(provider)) {
  throw new Error('Set GCP_WORKLOAD_IDENTITY_PROVIDER to the provider resource name from `terraform output`');
}
if (process.env.GITHUB_REPOSITORY !== 'restatedev/jepsen' || process.env.GITHUB_REF !== 'refs/heads/main') {
  throw new Error('Run this only from the Jepsen main workflow');
}

const url = new URL(process.env.ACTIONS_ID_TOKEN_REQUEST_URL!);
url.searchParams.set('audience', `https://iam.googleapis.com/${provider}`);
const github = await fetch(url, {
  headers: { Authorization: `Bearer ${process.env.ACTIONS_ID_TOKEN_REQUEST_TOKEN!}` },
  signal: AbortSignal.timeout(15000),
});
if (!github.ok) throw new Error(`GitHub identity request failed: ${github.status}`);
const { value: subjectToken } = await github.json() as { value: string };
console.log(`::add-mask::${subjectToken}`);

const sts = await fetch('https://sts.googleapis.com/v1/token', {
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    audience: `//iam.googleapis.com/${provider}`,
    grantType: 'urn:ietf:params:oauth:grant-type:token-exchange',
    requestedTokenType: 'urn:ietf:params:oauth:token-type:access_token',
    scope: 'https://www.googleapis.com/auth/devstorage.read_write',
    subjectTokenType: 'urn:ietf:params:oauth:token-type:jwt',
    subjectToken,
  }),
  signal: AbortSignal.timeout(15000),
});
// Google's error body names the reason (for example a failed attribute condition) and holds no token.
if (!sts.ok) throw new Error(`Google STS refused the exchange: ${sts.status} ${await sts.text()}`);
const { access_token: token } = await sts.json() as { access_token: string };
if (typeof token !== 'string' || !/^[A-Za-z0-9._~+/=-]+$/.test(token)) throw new Error('Unexpected Google STS response');
console.log(`::add-mask::${token}`);
writeFileSync(output, `GOOGLE_BEARER_TOKEN=${token}\n`, { mode: 0o600 });
chmodSync(output, 0o600);
console.log('Google access token written');
