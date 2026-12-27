/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
// Generated from rewrite-xml/src/main/antlr/XPathLexer.g4 by ANTLR 4.13.2
package org.openrewrite.xml.internal.grammar;

import org.antlr.v4.runtime.Lexer;
import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStream;
import org.antlr.v4.runtime.*;
import org.antlr.v4.runtime.atn.*;
import org.antlr.v4.runtime.dfa.DFA;
import org.antlr.v4.runtime.misc.*;

@SuppressWarnings({"all", "warnings", "unchecked", "unused", "cast", "CheckReturnValue", "this-escape"})
public class XPathLexer extends Lexer {
  static {
    RuntimeMetaData.checkVersion("4.13.2", RuntimeMetaData.VERSION);
  }

  protected static final DFA[] _decisionToDFA;
  protected static final PredictionContextCache _sharedContextCache =
    new PredictionContextCache();
  public static final int
    WS = 1, SLASH = 2, DOUBLE_SLASH = 3, AXIS_SEP = 4, LBRACKET = 5, RBRACKET = 6, LPAREN = 7,
    RPAREN = 8, AT = 9, DOTDOT = 10, DOT = 11, COMMA = 12, EQUALS = 13, NOT_EQUALS = 14,
    LTE = 15, GTE = 16, LT = 17, GT = 18, WILDCARD = 19, NUMBER = 20, AND = 21, OR = 22, TEXT = 23,
    COMMENT = 24, NODE = 25, PROCESSING_INSTRUCTION = 26, STRING_LITERAL = 27, QNAME = 28,
    NCNAME = 29;
  public static String[] channelNames = {
    "DEFAULT_TOKEN_CHANNEL", "HIDDEN"
  };

  public static String[] modeNames = {
    "DEFAULT_MODE"
  };

  private static String[] makeRuleNames() {
    return new String[]{
      "WS", "SLASH", "DOUBLE_SLASH", "AXIS_SEP", "LBRACKET", "RBRACKET", "LPAREN",
      "RPAREN", "AT", "DOTDOT", "DOT", "COMMA", "EQUALS", "NOT_EQUALS", "LTE",
      "GTE", "LT", "GT", "WILDCARD", "NUMBER", "AND", "OR", "TEXT", "COMMENT",
      "NODE", "PROCESSING_INSTRUCTION", "STRING_LITERAL", "QNAME", "NCNAME",
      "NCNAME_CHARS", "NAME_START_CHAR", "NAME_CHAR"
    };
  }
  public static final String[] ruleNames = makeRuleNames();

  private static String[] makeLiteralNames() {
    return new String[]{
      null, null, "'/'", "'//'", "'::'", "'['", "']'", "'('", "')'", "'@'",
      "'..'", "'.'", "','", "'='", "'!='", "'<='", "'>='", "'<'", "'>'", "'*'",
      null, "'and'", "'or'", "'text'", "'comment'", "'node'", "'processing-instruction'"
    };
  }
  private static final String[] _LITERAL_NAMES = makeLiteralNames();

  private static String[] makeSymbolicNames() {
    return new String[]{
      null, "WS", "SLASH", "DOUBLE_SLASH", "AXIS_SEP", "LBRACKET", "RBRACKET",
      "LPAREN", "RPAREN", "AT", "DOTDOT", "DOT", "COMMA", "EQUALS", "NOT_EQUALS",
      "LTE", "GTE", "LT", "GT", "WILDCARD", "NUMBER", "AND", "OR", "TEXT",
      "COMMENT", "NODE", "PROCESSING_INSTRUCTION", "STRING_LITERAL", "QNAME",
      "NCNAME"
    };
  }
  private static final String[] _SYMBOLIC_NAMES = makeSymbolicNames();
  public static final Vocabulary VOCABULARY = new VocabularyImpl(_LITERAL_NAMES, _SYMBOLIC_NAMES);

  /**
   * @deprecated Use {@link #VOCABULARY} instead.
   */
  @Deprecated
  public static final String[] tokenNames;

  static {
    tokenNames = new String[_SYMBOLIC_NAMES.length];
    for (int i = 0; i < tokenNames.length; i++) {
      tokenNames[i] = VOCABULARY.getLiteralName(i);
      if (tokenNames[i] == null) {
        tokenNames[i] = VOCABULARY.getSymbolicName(i);
      }

      if (tokenNames[i] == null) {
        tokenNames[i] = "<INVALID>";
      }
    }
  }

  @Override
  @Deprecated
  public String[] getTokenNames() {
    return tokenNames;
  }

  @Override

  public Vocabulary getVocabulary() {
    return VOCABULARY;
  }


  public XPathLexer(CharStream input) {
    super(input);
    _interp = new LexerATNSimulator(this, _ATN, _decisionToDFA, _sharedContextCache);
  }

  @Override
  public String getGrammarFileName() {
    return "XPathLexer.g4";
  }

  @Override
  public String[] getRuleNames() {
    return ruleNames;
  }

  @Override
  public String getSerializedATN() {
    return _serializedATN;
  }

  @Override
  public String[] getChannelNames() {
    return channelNames;
  }

  @Override
  public String[] getModeNames() {
    return modeNames;
  }

  @Override
  public ATN getATN() {
    return _ATN;
  }

  public static final String _serializedATN =
    "\u0004\u0000\u001d\u00d5\u0006\uffff\uffff\u0002\u0000\u0007\u0000\u0002" +
      "\u0001\u0007\u0001\u0002\u0002\u0007\u0002\u0002\u0003\u0007\u0003\u0002" +
      "\u0004\u0007\u0004\u0002\u0005\u0007\u0005\u0002\u0006\u0007\u0006\u0002" +
      "\u0007\u0007\u0007\u0002\b\u0007\b\u0002\t\u0007\t\u0002\n\u0007\n\u0002" +
      "\u000b\u0007\u000b\u0002\f\u0007\f\u0002\r\u0007\r\u0002\u000e\u0007\u000e" +
      "\u0002\u000f\u0007\u000f\u0002\u0010\u0007\u0010\u0002\u0011\u0007\u0011" +
      "\u0002\u0012\u0007\u0012\u0002\u0013\u0007\u0013\u0002\u0014\u0007\u0014" +
      "\u0002\u0015\u0007\u0015\u0002\u0016\u0007\u0016\u0002\u0017\u0007\u0017" +
      "\u0002\u0018\u0007\u0018\u0002\u0019\u0007\u0019\u0002\u001a\u0007\u001a" +
      "\u0002\u001b\u0007\u001b\u0002\u001c\u0007\u001c\u0002\u001d\u0007\u001d" +
      "\u0002\u001e\u0007\u001e\u0002\u001f\u0007\u001f\u0001\u0000\u0004\u0000" +
      "C\b\u0000\u000b\u0000\f\u0000D\u0001\u0000\u0001\u0000\u0001\u0001\u0001" +
      "\u0001\u0001\u0002\u0001\u0002\u0001\u0002\u0001\u0003\u0001\u0003\u0001" +
      "\u0003\u0001\u0004\u0001\u0004\u0001\u0005\u0001\u0005\u0001\u0006\u0001" +
      "\u0006\u0001\u0007\u0001\u0007\u0001\b\u0001\b\u0001\t\u0001\t\u0001\t" +
      "\u0001\n\u0001\n\u0001\u000b\u0001\u000b\u0001\f\u0001\f\u0001\r\u0001" +
      "\r\u0001\r\u0001\u000e\u0001\u000e\u0001\u000e\u0001\u000f\u0001\u000f" +
      "\u0001\u000f\u0001\u0010\u0001\u0010\u0001\u0011\u0001\u0011\u0001\u0012" +
      "\u0001\u0012\u0001\u0013\u0004\u0013t\b\u0013\u000b\u0013\f\u0013u\u0001" +
      "\u0013\u0001\u0013\u0004\u0013z\b\u0013\u000b\u0013\f\u0013{\u0003\u0013" +
      "~\b\u0013\u0001\u0014\u0001\u0014\u0001\u0014\u0001\u0014\u0001\u0015" +
      "\u0001\u0015\u0001\u0015\u0001\u0016\u0001\u0016\u0001\u0016\u0001\u0016" +
      "\u0001\u0016\u0001\u0017\u0001\u0017\u0001\u0017\u0001\u0017\u0001\u0017" +
      "\u0001\u0017\u0001\u0017\u0001\u0017\u0001\u0018\u0001\u0018\u0001\u0018" +
      "\u0001\u0018\u0001\u0018\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019" +
      "\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019" +
      "\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019" +
      "\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019\u0001\u0019" +
      "\u0001\u0019\u0001\u001a\u0001\u001a\u0005\u001a\u00b2\b\u001a\n\u001a" +
      "\f\u001a\u00b5\t\u001a\u0001\u001a\u0001\u001a\u0001\u001a\u0005\u001a" +
      "\u00ba\b\u001a\n\u001a\f\u001a\u00bd\t\u001a\u0001\u001a\u0003\u001a\u00c0" +
      "\b\u001a\u0001\u001b\u0001\u001b\u0001\u001b\u0001\u001b\u0001\u001c\u0001" +
      "\u001c\u0001\u001d\u0001\u001d\u0005\u001d\u00ca\b\u001d\n\u001d\f\u001d" +
      "\u00cd\t\u001d\u0001\u001e\u0003\u001e\u00d0\b\u001e\u0001\u001f\u0001" +
      "\u001f\u0003\u001f\u00d4\b\u001f\u0000\u0000 \u0001\u0001\u0003\u0002" +
      "\u0005\u0003\u0007\u0004\t\u0005\u000b\u0006\r\u0007\u000f\b\u0011\t\u0013" +
      "\n\u0015\u000b\u0017\f\u0019\r\u001b\u000e\u001d\u000f\u001f\u0010!\u0011" +
      "#\u0012%\u0013\'\u0014)\u0015+\u0016-\u0017/\u00181\u00193\u001a5\u001b" +
      "7\u001c9\u001d;\u0000=\u0000?\u0000\u0001\u0000\u0006\u0003\u0000\t\n" +
      "\r\r  \u0001\u000009\u0001\u0000\'\'\u0001\u0000\"\"\u000e\u0000AZ__a" +
      "z\u00c0\u00d6\u00d8\u00f6\u00f8\u02ff\u0370\u037d\u037f\u1fff\u200c\u200d" +
      "\u2070\u218f\u2c00\u2fef\u3001\u8000\ud7ff\u8000\uf900\u8000\ufdcf\u8000" +
      "\ufdf0\u8000\ufffd\u0005\u0000-.09\u00b7\u00b7\u0300\u036f\u203f\u2040" +
      "\u00da\u0000\u0001\u0001\u0000\u0000\u0000\u0000\u0003\u0001\u0000\u0000" +
      "\u0000\u0000\u0005\u0001\u0000\u0000\u0000\u0000\u0007\u0001\u0000\u0000" +
      "\u0000\u0000\t\u0001\u0000\u0000\u0000\u0000\u000b\u0001\u0000\u0000\u0000" +
      "\u0000\r\u0001\u0000\u0000\u0000\u0000\u000f\u0001\u0000\u0000\u0000\u0000" +
      "\u0011\u0001\u0000\u0000\u0000\u0000\u0013\u0001\u0000\u0000\u0000\u0000" +
      "\u0015\u0001\u0000\u0000\u0000\u0000\u0017\u0001\u0000\u0000\u0000\u0000" +
      "\u0019\u0001\u0000\u0000\u0000\u0000\u001b\u0001\u0000\u0000\u0000\u0000" +
      "\u001d\u0001\u0000\u0000\u0000\u0000\u001f\u0001\u0000\u0000\u0000\u0000" +
      "!\u0001\u0000\u0000\u0000\u0000#\u0001\u0000\u0000\u0000\u0000%\u0001" +
      "\u0000\u0000\u0000\u0000\'\u0001\u0000\u0000\u0000\u0000)\u0001\u0000" +
      "\u0000\u0000\u0000+\u0001\u0000\u0000\u0000\u0000-\u0001\u0000\u0000\u0000" +
      "\u0000/\u0001\u0000\u0000\u0000\u00001\u0001\u0000\u0000\u0000\u00003" +
      "\u0001\u0000\u0000\u0000\u00005\u0001\u0000\u0000\u0000\u00007\u0001\u0000" +
      "\u0000\u0000\u00009\u0001\u0000\u0000\u0000\u0001B\u0001\u0000\u0000\u0000" +
      "\u0003H\u0001\u0000\u0000\u0000\u0005J\u0001\u0000\u0000\u0000\u0007M" +
      "\u0001\u0000\u0000\u0000\tP\u0001\u0000\u0000\u0000\u000bR\u0001\u0000" +
      "\u0000\u0000\rT\u0001\u0000\u0000\u0000\u000fV\u0001\u0000\u0000\u0000" +
      "\u0011X\u0001\u0000\u0000\u0000\u0013Z\u0001\u0000\u0000\u0000\u0015]" +
      "\u0001\u0000\u0000\u0000\u0017_\u0001\u0000\u0000\u0000\u0019a\u0001\u0000" +
      "\u0000\u0000\u001bc\u0001\u0000\u0000\u0000\u001df\u0001\u0000\u0000\u0000" +
      "\u001fi\u0001\u0000\u0000\u0000!l\u0001\u0000\u0000\u0000#n\u0001\u0000" +
      "\u0000\u0000%p\u0001\u0000\u0000\u0000\'s\u0001\u0000\u0000\u0000)\u007f" +
      "\u0001\u0000\u0000\u0000+\u0083\u0001\u0000\u0000\u0000-\u0086\u0001\u0000" +
      "\u0000\u0000/\u008b\u0001\u0000\u0000\u00001\u0093\u0001\u0000\u0000\u0000" +
      "3\u0098\u0001\u0000\u0000\u00005\u00bf\u0001\u0000\u0000\u00007\u00c1" +
      "\u0001\u0000\u0000\u00009\u00c5\u0001\u0000\u0000\u0000;\u00c7\u0001\u0000" +
      "\u0000\u0000=\u00cf\u0001\u0000\u0000\u0000?\u00d3\u0001\u0000\u0000\u0000" +
      "AC\u0007\u0000\u0000\u0000BA\u0001\u0000\u0000\u0000CD\u0001\u0000\u0000" +
      "\u0000DB\u0001\u0000\u0000\u0000DE\u0001\u0000\u0000\u0000EF\u0001\u0000" +
      "\u0000\u0000FG\u0006\u0000\u0000\u0000G\u0002\u0001\u0000\u0000\u0000" +
      "HI\u0005/\u0000\u0000I\u0004\u0001\u0000\u0000\u0000JK\u0005/\u0000\u0000" +
      "KL\u0005/\u0000\u0000L\u0006\u0001\u0000\u0000\u0000MN\u0005:\u0000\u0000" +
      "NO\u0005:\u0000\u0000O\b\u0001\u0000\u0000\u0000PQ\u0005[\u0000\u0000" +
      "Q\n\u0001\u0000\u0000\u0000RS\u0005]\u0000\u0000S\f\u0001\u0000\u0000" +
      "\u0000TU\u0005(\u0000\u0000U\u000e\u0001\u0000\u0000\u0000VW\u0005)\u0000" +
      "\u0000W\u0010\u0001\u0000\u0000\u0000XY\u0005@\u0000\u0000Y\u0012\u0001" +
      "\u0000\u0000\u0000Z[\u0005.\u0000\u0000[\\\u0005.\u0000\u0000\\\u0014" +
      "\u0001\u0000\u0000\u0000]^\u0005.\u0000\u0000^\u0016\u0001\u0000\u0000" +
      "\u0000_`\u0005,\u0000\u0000`\u0018\u0001\u0000\u0000\u0000ab\u0005=\u0000" +
      "\u0000b\u001a\u0001\u0000\u0000\u0000cd\u0005!\u0000\u0000de\u0005=\u0000" +
      "\u0000e\u001c\u0001\u0000\u0000\u0000fg\u0005<\u0000\u0000gh\u0005=\u0000" +
      "\u0000h\u001e\u0001\u0000\u0000\u0000ij\u0005>\u0000\u0000jk\u0005=\u0000" +
      "\u0000k \u0001\u0000\u0000\u0000lm\u0005<\u0000\u0000m\"\u0001\u0000\u0000" +
      "\u0000no\u0005>\u0000\u0000o$\u0001\u0000\u0000\u0000pq\u0005*\u0000\u0000" +
      "q&\u0001\u0000\u0000\u0000rt\u0007\u0001\u0000\u0000sr\u0001\u0000\u0000" +
      "\u0000tu\u0001\u0000\u0000\u0000us\u0001\u0000\u0000\u0000uv\u0001\u0000" +
      "\u0000\u0000v}\u0001\u0000\u0000\u0000wy\u0005.\u0000\u0000xz\u0007\u0001" +
      "\u0000\u0000yx\u0001\u0000\u0000\u0000z{\u0001\u0000\u0000\u0000{y\u0001" +
      "\u0000\u0000\u0000{|\u0001\u0000\u0000\u0000|~\u0001\u0000\u0000\u0000" +
      "}w\u0001\u0000\u0000\u0000}~\u0001\u0000\u0000\u0000~(\u0001\u0000\u0000" +
      "\u0000\u007f\u0080\u0005a\u0000\u0000\u0080\u0081\u0005n\u0000\u0000\u0081" +
      "\u0082\u0005d\u0000\u0000\u0082*\u0001\u0000\u0000\u0000\u0083\u0084\u0005" +
      "o\u0000\u0000\u0084\u0085\u0005r\u0000\u0000\u0085,\u0001\u0000\u0000" +
      "\u0000\u0086\u0087\u0005t\u0000\u0000\u0087\u0088\u0005e\u0000\u0000\u0088" +
      "\u0089\u0005x\u0000\u0000\u0089\u008a\u0005t\u0000\u0000\u008a.\u0001" +
      "\u0000\u0000\u0000\u008b\u008c\u0005c\u0000\u0000\u008c\u008d\u0005o\u0000" +
      "\u0000\u008d\u008e\u0005m\u0000\u0000\u008e\u008f\u0005m\u0000\u0000\u008f" +
      "\u0090\u0005e\u0000\u0000\u0090\u0091\u0005n\u0000\u0000\u0091\u0092\u0005" +
      "t\u0000\u0000\u00920\u0001\u0000\u0000\u0000\u0093\u0094\u0005n\u0000" +
      "\u0000\u0094\u0095\u0005o\u0000\u0000\u0095\u0096\u0005d\u0000\u0000\u0096" +
      "\u0097\u0005e\u0000\u0000\u00972\u0001\u0000\u0000\u0000\u0098\u0099\u0005" +
      "p\u0000\u0000\u0099\u009a\u0005r\u0000\u0000\u009a\u009b\u0005o\u0000" +
      "\u0000\u009b\u009c\u0005c\u0000\u0000\u009c\u009d\u0005e\u0000\u0000\u009d" +
      "\u009e\u0005s\u0000\u0000\u009e\u009f\u0005s\u0000\u0000\u009f\u00a0\u0005" +
      "i\u0000\u0000\u00a0\u00a1\u0005n\u0000\u0000\u00a1\u00a2\u0005g\u0000" +
      "\u0000\u00a2\u00a3\u0005-\u0000\u0000\u00a3\u00a4\u0005i\u0000\u0000\u00a4" +
      "\u00a5\u0005n\u0000\u0000\u00a5\u00a6\u0005s\u0000\u0000\u00a6\u00a7\u0005" +
      "t\u0000\u0000\u00a7\u00a8\u0005r\u0000\u0000\u00a8\u00a9\u0005u\u0000" +
      "\u0000\u00a9\u00aa\u0005c\u0000\u0000\u00aa\u00ab\u0005t\u0000\u0000\u00ab" +
      "\u00ac\u0005i\u0000\u0000\u00ac\u00ad\u0005o\u0000\u0000\u00ad\u00ae\u0005" +
      "n\u0000\u0000\u00ae4\u0001\u0000\u0000\u0000\u00af\u00b3\u0005\'\u0000" +
      "\u0000\u00b0\u00b2\b\u0002\u0000\u0000\u00b1\u00b0\u0001\u0000\u0000\u0000" +
      "\u00b2\u00b5\u0001\u0000\u0000\u0000\u00b3\u00b1\u0001\u0000\u0000\u0000" +
      "\u00b3\u00b4\u0001\u0000\u0000\u0000\u00b4\u00b6\u0001\u0000\u0000\u0000" +
      "\u00b5\u00b3\u0001\u0000\u0000\u0000\u00b6\u00c0\u0005\'\u0000\u0000\u00b7" +
      "\u00bb\u0005\"\u0000\u0000\u00b8\u00ba\b\u0003\u0000\u0000\u00b9\u00b8" +
      "\u0001\u0000\u0000\u0000\u00ba\u00bd\u0001\u0000\u0000\u0000\u00bb\u00b9" +
      "\u0001\u0000\u0000\u0000\u00bb\u00bc\u0001\u0000\u0000\u0000\u00bc\u00be" +
      "\u0001\u0000\u0000\u0000\u00bd\u00bb\u0001\u0000\u0000\u0000\u00be\u00c0" +
      "\u0005\"\u0000\u0000\u00bf\u00af\u0001\u0000\u0000\u0000\u00bf\u00b7\u0001" +
      "\u0000\u0000\u0000\u00c06\u0001\u0000\u0000\u0000\u00c1\u00c2\u0003;\u001d" +
      "\u0000\u00c2\u00c3\u0005:\u0000\u0000\u00c3\u00c4\u0003;\u001d\u0000\u00c4" +
      "8\u0001\u0000\u0000\u0000\u00c5\u00c6\u0003;\u001d\u0000\u00c6:\u0001" +
      "\u0000\u0000\u0000\u00c7\u00cb\u0003=\u001e\u0000\u00c8\u00ca\u0003?\u001f" +
      "\u0000\u00c9\u00c8\u0001\u0000\u0000\u0000\u00ca\u00cd\u0001\u0000\u0000" +
      "\u0000\u00cb\u00c9\u0001\u0000\u0000\u0000\u00cb\u00cc\u0001\u0000\u0000" +
      "\u0000\u00cc<\u0001\u0000\u0000\u0000\u00cd\u00cb\u0001\u0000\u0000\u0000" +
      "\u00ce\u00d0\u0007\u0004\u0000\u0000\u00cf\u00ce\u0001\u0000\u0000\u0000" +
      "\u00d0>\u0001\u0000\u0000\u0000\u00d1\u00d4\u0003=\u001e\u0000\u00d2\u00d4" +
      "\u0007\u0005\u0000\u0000\u00d3\u00d1\u0001\u0000\u0000\u0000\u00d3\u00d2" +
      "\u0001\u0000\u0000\u0000\u00d4@\u0001\u0000\u0000\u0000\u000b\u0000Du" +
      "{}\u00b3\u00bb\u00bf\u00cb\u00cf\u00d3\u0001\u0006\u0000\u0000";
  public static final ATN _ATN =
    new ATNDeserializer().deserialize(_serializedATN.toCharArray());

  static {
    _decisionToDFA = new DFA[_ATN.getNumberOfDecisions()];
    for (int i = 0; i < _ATN.getNumberOfDecisions(); i++) {
      _decisionToDFA[i] = new DFA(_ATN.getDecisionState(i), i);
    }
  }
}
