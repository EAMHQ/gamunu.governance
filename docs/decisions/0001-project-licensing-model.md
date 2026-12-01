# Decision 0001: Project licensing model

- **Status:** Interim decision; EAM legal-owner ratification required
- **Date:** 2026-12-01

## Context

The repository currently contains an Apache-2.0 `LICENSE`. The gateway also
supports a signed product-license token for selected runtime APIs. A product
feature gate does not change the copyright license applying to source code or
create a separately licensed source-code edition.

No separate proprietary source repository, open-core module boundary,
contributor license agreement, or dual-license grant has been approved in
this repository.

## Decision

Keep all source code distributed in this repository under Apache-2.0 for now.
Do not describe the project as “open core,” imply that a proprietary module is
part of this source distribution, or imply that product-license enforcement
changes the Apache-2.0 rights to the code.

Any future change to a commercial/open-source boundary requires a new
decision, a documented code and dependency boundary, and review by the
authorized legal owner before implementation or publication.

## Alternatives considered

1. **Keep the entire repository Apache-2.0.** This matches the current license
   file and is the interim choice.
2. **Adopt an open-core split.** This needs a clearly separate commercial
   component and approved licensing/contribution terms; neither is defined
   here.
3. **Dual-license the same source.** This needs confirmed rights from all
   contributors and an approved legal process; that process is not present.

## Follow-up

The authorized EAM legal owner must ratify this interim decision and confirm
the copyright, trademark, and product-license relationship before a public
release.
