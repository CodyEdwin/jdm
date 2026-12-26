## Summary

What problem does this pull request solve, and how?

## Changes

- 

## Testing

- [ ] `./mvnw -B verify`
- [ ] `python3 scripts/smoke_e2e.py`
- [ ] `npm run test:extension`
- [ ] `npm run lint:extension`
- [ ] `npm run test:extension-e2e` (when touching extension runtime behaviour; needs Firefox + geckodriver)
- [ ] Screenshots regenerated with `./scripts/generate-screenshots.sh` (if UI changed)

## Checklist

- [ ] Tests cover the new behaviour (and fail without the change where practical)
- [ ] Docs and `CHANGELOG.md` updated where user-visible
- [ ] No secrets, tokens, cookies or private URLs included in code, logs, fixtures or screenshots
- [ ] Security implications considered (loopback API, header handling, filename sanitising, extension fallback)
- [ ] Changes are focused and consistent with the existing style
