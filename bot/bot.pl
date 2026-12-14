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
:- dynamic server_alive_confirmed/0.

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
    retractall(server_alive_confirmed),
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
    ( Status == alive
    -> retractall(server_alive_confirmed),
       assertz(server_alive_confirmed),
       strategy:reset_strategy
    ;  memberchk(Status, [spawning, ready])
    -> strategy:reset_strategy
    ;  true
    ),
    format("Entry result for ~w: ~w (spawn remaining: ~w ms)~n",
