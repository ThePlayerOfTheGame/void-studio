# Security

Void Studio runs Roblox Studio under Wine inside a PRoot Linux userland in the app's private storage.
WebStudio and the touch bridge listen only on 127.0.0.1, and the touch bridge needs a per-session token.

To report a security problem, please open a private security advisory on this repository (GitHub:
**Security → Report a vulnerability**) rather than a public issue. Problems in Termux:X11, Wine, FEX,
box64 or another project listed in [CREDITS.md](CREDITS.md) should also go to that project.
