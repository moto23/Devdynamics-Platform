# DevDynamics interface

Hallmark Custom app workflow. The engineering activity trace and adjacent UTC contribution calendar are the signature. The calendar drills into a day and the timeline gives that day its engineering context. The working application and its labeled demo fixture supply the visual material.

- Manrope Variable is self-hosted under the [SIL Open Font License](public/third-party/manrope-OFL.txt). Page titles use a compact 1.7–2.22rem scale, with smaller sentence-case labels and tabular numerals for counts.
- Semantic OKLCH tokens live in [tokens.css](src/tokens.css). Graphite carries the shell and data surfaces. Emerald marks selection and commit activity. Periwinkle separates pull requests and search context. Amber denotes waiting or timing context.
- Shared 13px surfaces and 8px controls establish hierarchy. Metric groups use dividers. The same row spacing, table headers, and wrapping rules carry across activity screens.
- A rail groups the seven work areas at desktop widths and becomes a disclosure below 60rem. Narrow tables scroll inside their own panel. Controls use visible keyboard focus, and the UI honors reduced-motion preferences.
- Filters and page cursors live in the URL. Loading, empty, and error states render beside the controls or content they affect.

The demo workspace is read-only. GitHub-sourced analytics and operator actions are available from the local gateway, with credentials confined to the server.
