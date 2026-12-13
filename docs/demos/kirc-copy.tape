Output docs/images/kirc-copy.gif

Set Shell "bash"
Set FontSize 14
Set Width 1200
Set Height 520
Set Padding 16
Set Theme "Catppuccin Mocha"
Set WindowBar Colorful
Set BorderRadius 8
Set TypingSpeed 45ms
Set Framerate 20

Type "kirc copy --platform linux/amd64 nginx:1.27 nginx.tar.gz"
Sleep 400ms
Enter

Wait+Screen@60s /exported/
Sleep 2.5s

Hide
Type "rm -f nginx.tar.gz"
Enter
Sleep 300ms
Show
