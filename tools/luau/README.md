# Studio plugin bytecode tools

Used to read Studio's signed built-in plugins (BuiltInPlugins/Optimized_Embedded_Signature/*.rbxm), whose scripts
are Luau bytecode (version 14 in Studio 0.748) in the `Source` property (type 29). Needs `lz4` and `zstandard`.

- `rbxmgrep.py FILE.rbxm,... PATTERN...` - count strings in the decompressed chunks
- `rbxmparse.py FILE.rbxm Name1,Name2` - write each matching script's bytecode to `mod_<ref>.bin`, print its path
- `luaudis.py mod_<ref>.bin` - disassemble (v14: each proto is prefixed by its byte size; table-with-constants
  entries are key varint + int32 constant index)

StudioLoadingIndicator.java was rebuilt from DeveloperFramework/UI/Components/LoadingIndicator this way.
