% Точка входа Prolog-бота. Запуск из каталога bot/: swipl bot.pl
:- use_module(src/net).
:- use_module(src/parser).
:- use_module(src/world).
:- use_module(src/strategy).
:- initialization(main, main).

:- discontiguous handle_term/1.

protocol_version(1).
bot_name("SnakeBot").
server_host(localhost).
server_port(9090).

:- dynamic last_decision_tick/1.
:- dynamic join_pending/0.

main :-
    format("Snake Arena Prolog bot~n"),
    server_host(Host), server_port(Port),
    format("Connecting to ~w:~w...~n", [Host, Port]),
    catch(run_bot(Host, Port), Error,
          ( print_message(error, Error), net:disconnect, halt(1) )).

run_bot(Host, Port) :-
    setup_call_cleanup(net:connect(Host, Port), bot_session, net:disconnect).

% Протокол v1: сервер присылает hello и начальный снимок до join.
bot_session :-
    retractall(last_decision_tick(_)),
    retractall(join_pending),
    strategy:reset_strategy,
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
    ( world:update_world(InitialState) -> true
    ; throw(error(invalid_initial_world_snapshot, _))
    ),
    ( world:me(Self) -> format("Unexpected pre-join identity: ~w~n", [Self]) ; true ),
    send_join,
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
    -> catch(handle_term(Term), Error,
             ( print_message(error, Error), format("Warning: message handling failed.~n") ))
    ; format("Warning: ignored an invalid server message.~n")
    ).

handle_term(welcome(Version, Id, Width, Height)) :-
    !,
    protocol_version(Expected),
    ( Version =:= Expected
    -> world:update_world(welcome(Version, Id, Width, Height)),
       retractall(join_pending),
       format("Joined as ~w; field: ~wx~w~n", [Id, Width, Height])
    ;  throw(error(protocol_version_mismatch(Version, Expected), _))
    ).
handle_term(entry_result(Player, Status, Remaining)) :-
    !,
    ( memberchk(Status, [alive, spawning, ready]) -> strategy:reset_strategy ; true ),
    format("Entry result for ~w: ~w (spawn remaining: ~w ms)~n",
           [Player, Status, Remaining]).
handle_term(Term) :-
    Term = state_update(_ServerTime, Tick, Phase, _Remaining,
                        _Players, _Snakes, _Food, _Scores, _Self, _Retry, _LastResult),
    !,
    ( world:update_world(Term)
    -> maybe_send_decision(Tick, Phase, Term)
    ;  format("Warning: rejected an inconsistent world snapshot.~n")
    ).
handle_term(event(death, Player, Reason)) :-
    !,
    strategy:reset_strategy,
    format("Player ~w died: ~w~n", [Player, Reason]).
handle_term(event(Kind, Player, Reason)) :-
    !,
    format("Event ~w for ~w: ~w~n", [Kind, Player, Reason]).
handle_term(round_result(_Result)) :-
    !,
    strategy:reset_strategy,
    format("Round finished; final result received.~n").
handle_term(players(Players)) :-
    !,
    length(Players, Count), format("Players response: ~w participant(s).~n", [Count]).
handle_term(scores(Scores, Ranking)) :-
    !,
    length(Scores, Count), length(Ranking, Ranked),
    format("Scores response: ~w score(s), ~w ranking row(s).~n", [Count, Ranked]).
handle_term(help(Commands)) :-
    !,
    length(Commands, Count), format("Help response: ~w command(s).~n", [Count]).
handle_term(error(Code, Message, Retry, Disconnect)) :-
    !,
    strategy:notify_error(Code),
    ( world:me(_) -> true ; retractall(join_pending) ),
    format("Server error ~w: ~s (retry ~w ms, disconnect=~w)~n",
           [Code, Message, Retry, Disconnect]).
handle_term(unknown(Type, _Dict)) :-
    !,
    format("Ignoring unknown server message type: ~w~n", [Type]).

% Игровые повороты отправляются не более одного раза на tick. Запрос
% возрождения отдельно ограничен флагом strategy:respawn_pending/0,
% потому что в intermission игровой tick не меняется.
maybe_send_decision(_Tick, _Phase, _Term) :-
    \+ world:me(_),
    world:join_retry_after(0),
    \+ join_pending,
    !, send_join.
maybe_send_decision(_Tick, Phase, Term) :-
    world:me(Id), world:player_status(Id, dead),
    memberchk(Phase, [playing, intermission]),
    strategy:choose_command(Term, command(Text, Reason)),
    !,
    send_command(Text, Reason).
maybe_send_decision(Tick, playing, Term) :-
    world:me(Id), world:player_status(Id, alive),
    \+ last_decision_tick(Tick),
    strategy:choose_command(Term, command(Text, Reason)),
    !,
    send_command(Text, Reason),
    retractall(last_decision_tick(_)),
    assertz(last_decision_tick(Tick)).
maybe_send_decision(_Tick, _Phase, _Term).

send_command(Text, Reason) :-
    net:send_line(_{type:command, text:Text, reason:Reason}),
    format("Command: ~s (~s)~n", [Text, Reason]).


send_join :-
    bot_name(Name),
    net:send_line(_{type:join, name:Name, kind:bot}),
    retractall(join_pending), assertz(join_pending),
    format("Join request sent as ~s.~n", [Name]).
