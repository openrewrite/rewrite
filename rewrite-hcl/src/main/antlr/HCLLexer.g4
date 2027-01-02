lexer grammar HCLLexer;

@lexer::header
{import java.util.Stack;}

@lexer::members
{
    private enum Scope {
        INTERPOLATION,
        OBJECT,
        TUPLE,
        FOR
    }

    private Stack<Scope> scopes = new Stack<Scope>();
    private Stack<String> heredocIdentifier = new Stack<String>();
    private int previousTokenType;

    @Override
    public void emit(Token token) {
        super.emit(token);
        if (token.getChannel() == DEFAULT_TOKEN_CHANNEL) {
            previousTokenType = token.getType();
        }
    }

    // HCL has no reserved words: `if` and `in` are only keywords directly within a for expression
    // https://github.com/hashicorp/hcl/blob/main/hclsyntax/spec.md#keywords
    private boolean isForKeyword() {
        return !scopes.isEmpty() && scopes.peek() == Scope.FOR && previousTokenType != DOT;
    }
}

FOR_BRACE             : '{' (WS|NEWLINE|COMMENT|LINE_COMMENT NEWLINE)* 'for' WS { scopes.push(Scope.FOR); };
FOR_BRACK             : '[' (WS|NEWLINE|COMMENT|LINE_COMMENT NEWLINE)* 'for' WS { scopes.push(Scope.FOR); };

IF              : 'if' { if (!isForKeyword()) setType(Identifier); };
IN              : 'in' { if (!isForKeyword()) setType(Identifier); };

BooleanLiteral
    : 'true'
    | 'false'
    ;

NULL                            : 'null';

LBRACE                          : '{'
{
    scopes.push(Scope.OBJECT);
};

RBRACE                          : '}'
{
    if(!scopes.isEmpty()) {
        if(scopes.pop() == Scope.INTERPOLATION) {
            popMode();
        } else {
            // closing an object, stay in the default mode
        }
    }
};

ASSIGN          : '=';

fragment StringLiteralChar
    : ~[\n\r%$"\\]
    | EscapeSequence
    ;

Identifier
    : Letter (LetterOrDigit | '-')*
    ;

// Lexical Elements - Comments and Whitespace
// https://github.com/hashicorp/hcl2/blob/master/hcl/hclsyntax/spec.md#comments-and-whitespace
WS              : [ \t\u000C]+                             -> channel(HIDDEN);
COMMENT         : '/*' .*? '*/'                            -> channel(HIDDEN);
LINE_COMMENT    : ('//' | '#') ~[\r\n]* -> channel(HIDDEN);
NEWLINE         : ('\r\n' | '\r' | '\n')                   -> channel(HIDDEN);

fragment LetterOrDigit
    : Letter
    | [0-9]
    ;

fragment Letter
    : [a-zA-Z$_]
    | ~[\u0000-\u007F\uD800-\uDBFF] // covers all characters above 0x7F which are not a surrogate
    | [\uD800-\uDBFF] [\uDC00-\uDFFF] // covers UTF-16 surrogate pairs encodings for U+10000 to U+10FFFF
    ;

// Other fragments for use in template expressions

fragment EscapeSequence
    : '\\' [nrt"\\]
    | '\\' 'u' HexDigit HexDigit HexDigit HexDigit
    | '\\' 'U' HexDigit HexDigit HexDigit HexDigit HexDigit HexDigit HexDigit HexDigit
    ;

fragment HexDigit
    : [0-9a-fA-F]
    ;

// Lexical Elements - Literals
// https://github.com/hashicorp/hcl2/blob/master/hcl/hclsyntax/spec.md#numeric-literals

NumericLiteral
    : [0-9]+ '.' [0-9]+ ExponentPart?
    | [0-9]+ ExponentPart
    | [0-9]+
    ;

fragment ExponentPart
    : [eE] [+\-]? [0-9]+
    ;

QUOTE                               : '"'       -> pushMode(TEMPLATE);

// Lexical Elements - Operators and Delimiters
// https://github.com/hashicorp/hcl2/blob/master/hcl/hclsyntax/spec.md#operators-and-delimiters

HEREDOC_START                       : '<<' '-'? -> pushMode(HEREDOC_PREAMBLE);

PLUS                            : '+';
AND                             : '&&';
EQ                              : '==';
LT                              : '<';
DOUBLE_COLON                    : '::';
COLON                           : ':';
LBRACK                          : '[' { scopes.push(Scope.TUPLE); };
LPAREN                          : '(';
MINUS                           : '-';
OR                              : '||';
NEQ                             : '!=';
GT                              : '>';
QUESTION                        : '?';
RBRACK                          : ']' { if (!scopes.isEmpty()) scopes.pop(); };
RPAREN                          : ')';
MUL                             : '*';
NOT                             : '!';
LEQ                             : '<=';
DOT                             : '.';
DIV                             : '/';
GEQ                             : '>=';
ARROW                           : '=>';
COMMA                           : ',';
MOD                             : '%';
ELLIPSIS                        : '...';
TILDE                           : '~';


// ----------------------------------------------------------------------------------------------
mode TEMPLATE;
// ----------------------------------------------------------------------------------------------

TEMPLATE_INTERPOLATION_START    : '${' {scopes.push(Scope.INTERPOLATION);} -> pushMode(DEFAULT_MODE);
//TEMPLATE_DIRECTIVE_START        : '%{' -> pushMode(DEFAULT_MODE);

TemplateStringLiteral
    : TemplateStringLiteralChar+
    ;

TemplateStringLiteralChar
    : ~[\n\r%$"\\]
    | '$' '$'
    | '$' {_input.LA(1) != '{'}?
    | '%' '%'
    | '%' {_input.LA(1) != '{'}?
    | EscapeSequence
    ;

END_QUOTE           : '"' -> type(QUOTE), popMode;

// ----------------------------------------------------------------------------------------------
mode HEREDOC_PREAMBLE;
// ----------------------------------------------------------------------------------------------
HP_NEWLINE : '\n' -> type(NEWLINE), mode(HEREDOC);
HP_WS              : [ \t\r\u000C]+                           -> channel(HIDDEN);
HP_COMMENT         : '/*' .*? '*/'                            -> channel(HIDDEN);
HP_LINE_COMMENT    : ('//' | '#') ~[\r\n]* '\r'? -> channel(HIDDEN);

HPIdentifier : Letter (LetterOrDigit | '-')* {
    heredocIdentifier.push(getText());
} -> type(Identifier);

// ----------------------------------------------------------------------------------------------
mode HEREDOC;
// ----------------------------------------------------------------------------------------------

H_NEWLINE                         : '\n' -> type(NEWLINE);

H_TEMPLATE_INTERPOLATION_START    : '${' {scopes.push(Scope.INTERPOLATION);} -> type(TEMPLATE_INTERPOLATION_START), pushMode(DEFAULT_MODE);
//H_TEMPLATE_DIRECTIVE_START        : '%{' -> type(TEMPLATE_DIRECTIVE_START), pushMode(DEFAULT_MODE);

HTemplateLiteral : HTemplateLiteralChar+
{
  if(!heredocIdentifier.isEmpty() && getText().endsWith(heredocIdentifier.peek())) {
      setType(Identifier);
      heredocIdentifier.pop();
      popMode();
  }
};

HTemplateLiteralChar
    : ~[\n\r%$]
    | '$' ~[{]
    | '%' ~[{]
    | EscapeSequence
    ;
