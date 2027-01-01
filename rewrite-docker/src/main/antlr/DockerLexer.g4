// $antlr-format alignTrailingComments true, columnLimit 150, maxEmptyLinesToKeep 1, reflowComments false, useTab false
// $antlr-format allowShortRulesOnASingleLine true, allowShortBlocksOnASingleLine true, minEmptyLines 0, alignSemicolons ownLine
// $antlr-format alignColons trailing, singleLineOverrulesHangingColon true, alignLexerCommands true, alignLabels true, alignTrailers true

lexer grammar DockerLexer;

@lexer::header
{import java.util.LinkedList;
import java.util.Queue;}

@lexer::members
{
    // Use a queue (FIFO) for the heredoc openers (`<<EOF`, `<<-"EOF"`) so they are matched in order of declaration
    private Queue<String> heredocOpeners = new LinkedList<String>();
    // Track if we're at the start of a logical line (where instructions can appear)
    private boolean atLineStart = true;
    // Track if we're after FROM to recognize AS as a keyword (for stage aliasing)
    private boolean afterFrom = false;
    // Track if we're after HEALTHCHECK to recognize CMD/NONE as keywords
    private boolean afterHealthcheck = false;
    // Track if only parser directives came before, since Docker reads `# key=value` as a comment anywhere else
    private boolean directivesAllowed = true;
    // Track if the instruction goes on after a line continuation, past any comments and empty lines
    private boolean continued = false;

    @Override
    public void emit(Token token) {
        int type = token.getType();
        directivesAllowed &= type == PARSER_DIRECTIVE || type == NEWLINE;
        if (type == LINE_CONTINUATION) {
            continued = true;
        } else if (token.getChannel() == Token.DEFAULT_CHANNEL) {
            continued = false;
        }
        super.emit(token);
    }

    private boolean closesHeredoc(String line) {
        String opener = heredocOpeners.peek();
        if (opener == null) {
            return false;
        }
        // `<<-` lets tabs precede the closing marker
        boolean indented = opener.charAt(2) == '-';
        String marker = opener.substring(indented ? 3 : 2).replaceAll("[\"']", "");
        return marker.equals(indented ? line.replaceFirst("^\t+", "") : line);
    }
}

options {
    caseInsensitive = true;
}

// Parser directives (must be at the beginning of file)
PARSER_DIRECTIVE : '#' WS_CHAR* [A-Z_]+ WS_CHAR* '=' ~[\r\n]* { if (!directivesAllowed) { setType(COMMENT); setChannel(HIDDEN); } };

// Comments (after parser directives) - HIDDEN in main mode
COMMENT : '#' ~[\r\n]* -> channel(HIDDEN);

// Instructions (case-insensitive)
// Instructions are only recognized at line start. Otherwise they become UNQUOTED_TEXT.
// This eliminates ambiguity between instruction keywords and shell command text.
FROM       : 'FROM'       { if (!atLineStart) setType(UNQUOTED_TEXT); else afterFrom = true; atLineStart = false; };
RUN        : 'RUN'        { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
// CMD is a keyword at line start (CMD instruction) or after HEALTHCHECK
CMD        : 'CMD'        { if (!atLineStart && !afterHealthcheck) setType(UNQUOTED_TEXT); atLineStart = false; afterHealthcheck = false; };
// NONE is only a keyword after HEALTHCHECK
NONE       : 'NONE'       { if (!afterHealthcheck) setType(UNQUOTED_TEXT); atLineStart = false; afterHealthcheck = false; };
LABEL      : 'LABEL'      { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
EXPOSE     : 'EXPOSE'     { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
ENV        : 'ENV'        { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
ADD        : 'ADD'        { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
COPY       : 'COPY'       { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
ENTRYPOINT : 'ENTRYPOINT' { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
VOLUME     : 'VOLUME'     { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
USER       : 'USER'       { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
WORKDIR    : 'WORKDIR'    { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
ARG        : 'ARG'        { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
// ONBUILD is special: it keeps atLineStart true so the following instruction is recognized
ONBUILD    : 'ONBUILD'    { if (!atLineStart) setType(UNQUOTED_TEXT); /* atLineStart stays true */ };
STOPSIGNAL : 'STOPSIGNAL' { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
// HEALTHCHECK is special: it keeps atLineStart true and sets afterHealthcheck so CMD/NONE are recognized after flags
HEALTHCHECK: 'HEALTHCHECK'{ if (!atLineStart) setType(UNQUOTED_TEXT); else afterHealthcheck = true; /* atLineStart stays true */ };
SHELL      : 'SHELL'      { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };
MAINTAINER : 'MAINTAINER' { if (!atLineStart) setType(UNQUOTED_TEXT); atLineStart = false; };

// AS is only a keyword after FROM (for stage aliasing)
AS         : 'AS' { if (!afterFrom) setType(UNQUOTED_TEXT); atLineStart = false; afterFrom = false; };

// Heredoc start - captures <<EOF, <<-EOF or <<"EOF" including the identifier and switches to HEREDOC_PREAMBLE mode
HEREDOC_START : HEREDOC_OPENER {
    heredocOpeners.add(getText());
    atLineStart = false;
} -> pushMode(HEREDOC_PREAMBLE);

fragment HEREDOC_OPENER : '<<' '-'? ( HEREDOC_MARKER | '"' HEREDOC_MARKER '"' | '\'' HEREDOC_MARKER '\'' );
fragment HEREDOC_MARKER : [A-Z_][A-Z0-9_]*;

// Line continuation - HIDDEN in main mode
// Supports both backslash (Linux) and backtick (Windows with # escape=`)
LINE_CONTINUATION : ('\\' | '`') [ \t]* '\r'? '\n' -> channel(HIDDEN);

// JSON array delimiters (for exec form) - no mode switching, handled in parser
LBRACKET : '[' { atLineStart = false; };
RBRACKET : ']' { atLineStart = false; };
COMMA    : ',' { atLineStart = false; };

// Assignment (used in ENV, ARG, LABEL, etc.)
EQUALS     : '=' { if (!afterHealthcheck) atLineStart = false; };

// Flag with optional value: --name or --name=value
// Captures the entire flag as a single token, stopping at whitespace
// This avoids the greedy flagValue+ parsing issue while keeping shell commands working
// Flag values can contain quoted strings (which may include spaces)
FLAG : '--' [a-z] [a-z0-9_-]* ('=' FLAG_VALUE_PART+)? { if (!afterHealthcheck) atLineStart = false; };
fragment FLAG_VALUE_PART
    : '"' ( '\\' ~[\r\n] | ~["\\\r\n] )* '"'   // Double-quoted string (with escapes)
    | '\'' ~['\r\n]* '\''                        // Single-quoted string (literal)
    | ~[ \t\r\n"'\\]                             // Unquoted character
    | '\\' ~[\r\n]                               // Escaped character
    ;

// Standalone -- (double dash without flag name) - used in shell commands
DASH_DASH  : '--' { if (!afterHealthcheck) atLineStart = false; };

// Unquoted text fragment (to be used in UNQUOTED_TEXT)
// This matches text that doesn't start with -- or <<
// Note: < is excluded to allow HEREDOC_START (<<) to match
fragment UNQUOTED_CHAR : ~[ \t\r\n\\"'$[\]=<];
fragment ESCAPED_CHAR : '\\' ~[\r\n];
// A word that goes on at the very start of the next line, where a `#` would start a comment instead
fragment CONTINUED_CHAR : '\\' '\r'? '\n' ~[# \t\r\n\\"'$[\]=<];
fragment WORD_CHAR : UNQUOTED_CHAR | ESCAPED_CHAR | CONTINUED_CHAR;

// String literals
// Double-quoted strings support escape sequences, line continuation, and bare newlines
// Backtick followed by whitespace+newline is continuation; standalone backtick is regular char
// Bare newlines are allowed (e.g., comment lines inside PowerShell strings don't need trailing backtick)
DOUBLE_QUOTED_STRING : '"' ( ESCAPE_SEQUENCE | INLINE_CONTINUATION | '`' | [\r\n] | ~["\\\r\n`] )* '"' { if (!afterHealthcheck) atLineStart = false; };
// Single-quoted strings in shell are literal - no escape processing inside
// But they DO support line continuation (backslash or backtick followed by newline)
// Bare newlines are also allowed for multi-line strings
SINGLE_QUOTED_STRING : '\'' ( INLINE_CONTINUATION | [\r\n] | ~['\r\n] )* '\'' { if (!afterHealthcheck) atLineStart = false; };

// Inline line continuation (inside strings) - backtick or backslash followed by newline
fragment INLINE_CONTINUATION : ('\\' | '`') [ \t]* [\r\n]+;

fragment ESCAPE_SEQUENCE
    : '\\' ~[\r\n]   // Backslash followed by any char except newline (includes \n, \t, \\, \", Windows paths like \P)
    ;

fragment HEX_DIGIT : [0-9A-F];

// Environment variable reference
ENV_VAR : ('$' '{' [A-Z_][A-Z0-9_]* ( ':-' | ':+' | ':' )? ~[}]* '}' | '$' [A-Z_][A-Z0-9_]*) { atLineStart = false; };

// Special shell variables ($!, $$, $?, $#, $@, $*, $0-$9)
SPECIAL_VAR : '$' [!$?#@*0-9] { atLineStart = false; };

// Command substitution $(command) or $((arithmetic))
// Handles nested parentheses by counting them
COMMAND_SUBST : '$(' ( COMMAND_SUBST | ~[()] | '(' COMMAND_SUBST_INNER* ')' )* ')' { atLineStart = false; };
fragment COMMAND_SUBST_INNER : COMMAND_SUBST | ~[()];

// Backtick command substitution `command`
// First char after backtick must NOT be whitespace/newline (which would be line continuation)
// Content cannot span newlines (backtick command substitution doesn't support that)
BACKTICK_SUBST : '`' ~[ \t\r\n`] ~[`\r\n]* '`' { atLineStart = false; };

// Lone dollar sign that doesn't match ENV_VAR, SPECIAL_VAR, or COMMAND_SUBST
// This handles cases like $'hello' (bash ANSI-C quoting) where $ precedes a quote
DOLLAR : '$' { atLineStart = false; };

// Unquoted text (arguments, file paths, etc.)
// This should be after more specific tokens
// Note: comma is NOT excluded here - it's only special in JSON arrays
// We structure this to not match text starting with -- (so DASH_DASH can match first)
// Also exclude < from starting char to allow HEREDOC_START (<<) to match
UNQUOTED_TEXT
    : ( ~[-< \t\r\n\\"'$[\]=] WORD_CHAR*   // Start with non-hyphen, non-<, non-space
    | '-' ~[- \t\r\n\\"'$[\]=<] WORD_CHAR*  // Single hyphen followed by non-hyphen, non-space
    | '-'  // Just a hyphen by itself
    | '<' ~[< \t\r\n\\"'$[\]=] WORD_CHAR*  // Single < followed by non-<
    | '<'  // Just a < by itself
    | '<<<'  // A here-string, whose text is on the same line
    | ESCAPED_CHAR WORD_CHAR*  // Start with escaped char (e.g., \; in find -exec)
    ) { if (!afterHealthcheck) atLineStart = false; }
    ;

// Whitespace - HIDDEN in main mode
WS : WS_CHAR+ -> channel(HIDDEN);

fragment WS_CHAR : [ \t];

// Newlines - HIDDEN in main mode, reset state for next line
NEWLINE : NEWLINE_CHAR+ { if (!continued) { atLineStart = true; afterFrom = false; afterHealthcheck = false; } } -> channel(HIDDEN);

fragment NEWLINE_CHAR : [\r\n];

// ----------------------------------------------------------------------------------------------
// HEREDOC_PREAMBLE mode - for parsing shell command preamble after heredoc marker(s)
// The heredoc identifier (e.g., EOF) is already captured in HEREDOC_START
// This mode handles the shell command text including additional heredoc markers for multi-heredoc.
// ----------------------------------------------------------------------------------------------
mode HEREDOC_PREAMBLE;

// Line continuation in preamble - stay in HEREDOC_PREAMBLE mode
HP_LINE_CONTINUATION : ('\\' | '`') [ \t]* '\r'? '\n' -> channel(HIDDEN);

// Newline without continuation - transition to HEREDOC mode for body content
HP_NEWLINE : '\n' -> type(NEWLINE), mode(HEREDOC);

HP_WS      : [ \t\r\u000C]+ -> channel(HIDDEN);
HP_COMMENT : '/*' .*? '*/'  -> channel(HIDDEN);
HP_LINE_COMMENT : ('//' | '#') ~[\r\n]* '\r'? -> channel(HIDDEN);

// Additional heredoc marker in preamble (for multi-heredoc support)
HP_HEREDOC_START : HEREDOC_OPENER { heredocOpeners.add(getText()); } -> type(HEREDOC_START);

// Any text on the heredoc line after the marker (destination paths, interpreter names, shell commands, etc.)
// Exclude < to allow HP_HEREDOC_START to match <<
// Exclude \ and ` to allow HP_LINE_CONTINUATION to match
HP_UNQUOTED_TEXT : ( ~[<\\` \t\r\n]+
                   | '<' ~[< \t\r\n] ~[ \t\r\n]*  // single < followed by non-< char
                   | '<'  // standalone <
                   | '<<<'
                   ) -> type(UNQUOTED_TEXT);

// ----------------------------------------------------------------------------------------------
// HEREDOC mode - for parsing heredoc content
// Supports multiple heredocs by only popping mode when all markers have been matched.
// ----------------------------------------------------------------------------------------------
mode HEREDOC;

H_NEWLINE : '\r'? '\n' -> type(NEWLINE);
H_CARRIAGE_RETURN : '\r' -> type(HEREDOC_CONTENT);

// Match heredoc content lines - emit as HEREDOC_CONTENT unless it's an ending identifier
// For multi-heredoc, we only popMode when the queue is empty (all markers matched in FIFO order)
HEREDOC_CONTENT : ~[\r\n]+
{
  if(closesHeredoc(getText())) {
      setType(UNQUOTED_TEXT);
      heredocOpeners.poll();  // Remove from front of queue (FIFO)
      // Only pop mode when all heredoc markers have been matched
      if(heredocOpeners.isEmpty()) {
          popMode();
          atLineStart = true;  // After heredoc ends, next line is at line start
      }
  }
};

