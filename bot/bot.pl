% Точка входа Prolog-бота. Запуск из каталога bot/: swipl bot.pl
:- discontiguous handle_term/1.

:- use_module(src/net).
:- use_module(src/parser).
:- use_module(src/world).
:- use_module(src/strategy).
:- initialization(main, main).

protocol_version(1).
bot_name("SnakeBot").
server_host(localhost).
server_port(9090).

:- dynamic last_decision_tick/1.

main :-
    format("Snake Arena Prolog bot~n"),
    server_host(Host), server_port(Port),
    format("Connecting to ~w:~w...~n", [Host, Port]),
    catch(run_bot(Host, Port), Error,
          ( print_message(error, Error), net:disconnect, halt(1) )).

run_bot(Host, Port) :-
    setup_call_cleanup(net:connect(Host, Port), bot_session, net:disconnect).

% Сервер отправляет hello и полный начальный снимок ДО того, как клиент
% должен послать join. Конфигурация из hello сохраняется отдельно.
bot_session :-
    retractall(last_decision_tick(_)),
    world:reset_world,
    receive_required(Hello),
    ( Hello = hello(Version, _Config) -> true
    ; throw(error(unexpected_handshake_message(Hello), _)) ),
    protocol_version(Expected),
    ( Version =:= Expected -> true
    ; throw(error(protocol_version_mismatch(Version, Expected), _)) ),
    world:update_world(Hello),
    receive_required(InitialState),
    ( InitialState = state_update(_, _, _, _, _, _, _, _, _, _, _) -> true
    ; throw(error(unexpected_handshake_message(InitialState), _)) ),
    world:update_world(InitialState),
    ( world:me(Self) -> format("Unexpected pre-join identity: ~w~n", [Self]) ; true ),
    bot_name(Name),
    net:send_line(_{type:join, name:Name, kind:bot}),
    format("Join request sent as ~s.~n", [Name]),
    message_loop.

receive_required(Term) :-
    ( net:read_line_msg(Line)
    -> ( parse_line(Line, Term) -> true
       ; throw(error(invalid_handshake_message, _)) )
    ; throw(error(server_closed_during_handshake, _))
    ).

message_loop :-
    ( net:read_line_msg(Line)
    -> handle_line(Line), message_loop
    ; format("Server closed the connection.~n")
    ).

parse_line(Line, Term) :-
    catch(parser:parse_message(Line, Term), Error,
          ( print_message(warning, Error), fail )).

handle_line(Line) :-
    ( parse_line(Line, Term)
    -> handle_term(Term)
    ; format("Warning: ignored an invalid server message.~n")
    ).

handle_term(welcome(Version, Id, Width, Height)) :-
    !,
    protocol_version(Expected),
    ( Version =:= Expected
    -> world:update_world(welcome(Version, Id, Width, Height)),
       format("Joined as ~w; field: ~wx~w~n", [Id, Width, Height])
    ;  throw(error(protocol_version_mismatch(Version, Expected), _))
    ).
handle_term(entry_result(Player, Status, Remaining)) :-
    !,
    format("Entry result for ~w: ~w (spawn remaining: ~w ms)~n",
           [Player, Status, Remaining]).
handle_term(Term) :-
    Term = state_update(_ServerTime, Tick, Phase, _Remaining,
                        _Players, _Snakes, _Food, _Scores, _Self, _Retry, _LastResult),
    !,
    world:update_world(Term),
    maybe_send_decision(Tick, Phase, Term).

% Сервер может прислать несколько полных снимков с одним tick (например, после
% изменения состава игроков). Не отправляем несколько поворотов на один тик.
maybe_send_decision(Tick, Phase, Term) :-
    ( last_decision_tick(Tick)
    -> true
    ;  ( strategy:choose_command(Term, command(Text, Reason))
       -> net:send_line(_{type:command, text:Text, reason:Reason}),
          retractall(last_decision_tick(_)),
          assertz(last_decision_tick(Tick)),
          format("tick ~w [~w]: ~s (~s)~n", [Tick, Phase, Text, Reason])
       ;  true
       )
    ).
handle_term(event(death, Player, Reason)) :-
    !, format("Player ~w died: ~w~n", [Player, Reason]).
handle_term(event(Kind, Player, Reason)) :-
    !, format("Event ~w for ~w: ~w~n", [Kind, Player, Reason]).
handle_term(round_result(_Result)) :-
    !, format("Round finished; final result received.~n").
handle_term(players(Players)) :-
    !, length(Players, Count), format("Players response: ~w participant(s).~n", [Count]).
handle_term(scores(Scores, Ranking)) :-
    !, length(Scores, Count), length(Ranking, Ranked),
    format("Scores response: ~w score(s), ~w ranking row(s).~n", [Count, Ranked]).
handle_term(help(Commands)) :-
    !, length(Commands, Count), format("Help response: ~w command(s).~n", [Count]).
handle_term(error(Code, Message, Retry, Disconnect)) :-
    !,
    format("Server error ~w: ~s (retry ~w ms, disconnect=~w)~n",
           [Code, Message, Retry, Disconnect]).
handle_term(unknown(Type, _Dict)) :-
    !, format("Ignoring unknown server message type: ~w~n", [Type]).
