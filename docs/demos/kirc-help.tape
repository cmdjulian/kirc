Output docs/images/kirc-help.gif

Set Shell "bash"
Set FontSize 14
Set Width 1280
Set Height 860
Set Padding 16
Set Theme "Catppuccin Mocha"
Set WindowBar Colorful
Set BorderRadius 8
Set TypingSpeed 45ms
Set Framerate 15

Type "kirc version"
Sleep 400ms
Enter

Wait+Screen@15s /Specs/
Sleep 2.5s

Type "kirc --help"
Sleep 400ms
Enter

Wait+Screen@15s /Examples:/
Sleep 3.5s
