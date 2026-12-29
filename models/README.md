# models: the pins, not the bytes

The model files are in the `suci-models` repository (`suci-platform/suci-models`), one folder per model. Each folder here keeps `pieces.json`
(packed into the server's jar; the folder the server finds must hold the same bytes), the card and the model's LICENSE.
How the server finds the files: `docs/CONFIGURATION.md`, `suci.models.dir`.

`runtime/<runtime>/<platform>/pieces.json` pins the llama.cpp `llama-server` package of the bundled language model (S13) in the same way: the
`pieces.json` beside `llama-runtime.zip` in `suci-models` must be these bytes. `runtime` is a reserved name, never a model.
